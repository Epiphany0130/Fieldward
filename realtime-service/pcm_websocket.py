"""Test-only PCM protocol. A caller must inject a local fake coordinator."""
import asyncio
import base64
import concurrent.futures
import hashlib
import hmac
import json
import threading

from local_call_media import call_media
from mimo_turn import TurnError
from pcm_segment import PcmSegment
from websocket_transport import WebSocketTransport


def fake_pcm_secret(secret):
    """Domain-separate synthetic PCM grants from Java-issued grants."""
    return hmac.new(secret, b'fieldward synthetic pcm grant v1', hashlib.sha256).digest()


class PcmWebSocketTransport(WebSocketTransport):
    def __init__(self, secret, coordinator_factory, clock, authority=None, diagnosis_factory=None, diagnosis_coordinator_factory=None, local_video=False, fixture_answers=None):
        if diagnosis_factory is None:
            if authority is not None:
                raise ValueError('synthetic PCM cannot use Java grant authority')
            secret = fake_pcm_secret(secret)
        super().__init__(secret, None, clock, authority=authority)
        self.factory = coordinator_factory
        if diagnosis_factory is not None and (not callable(diagnosis_factory) or authority is None):
            raise ValueError('diagnosis requires shared authority')
        if local_video and diagnosis_factory is None:
            raise ValueError('video requires a bound diagnosis')
        self.fixture_answers = fixture_answers
        self.local_video = local_video
        self.diagnosis_factory = diagnosis_factory
        self.diagnosis_coordinator_factory = diagnosis_coordinator_factory
        self.pending_diagnoses = []
        self._reserved = False
        self.evidence_timeout = 5
        self.admission_timeout = 5
        self._admission_slots = threading.BoundedSemaphore(2)
        # Planning/report generation can take longer than the five-second I/O
        # checkpoints; keep a bounded allowance for model and API calls.
        self.completion_timeout = 30
        self.renew_interval = None  # Explicit opt-in for local synthetic tests only.
        self.renew_timeout = 5

    async def _issue_ticket(self, account, session, grant, **media):
        # A network/DNS worker can outlive its timeout. Never queue unbounded
        # admission work; keep the slot until the actual worker exits.
        if not self._admission_slots.acquire(blocking=False):
            raise RuntimeError('admission busy')
        future = concurrent.futures.Future()
        guard = threading.Lock()
        state = {'stale': False, 'discarded': False}
        def discard_if_stale(done):
            with guard:
                if not state['stale'] or state['discarded']:
                    return
                state['discarded'] = True
            try: self.authority.discard(done.result())
            except Exception: pass
        future.add_done_callback(discard_if_stale)
        def run():
            try: future.set_result(self.authority.issue(account, session, grant, **media))
            except BaseException as error: future.set_exception(error)
            finally: self._admission_slots.release()
        try:
            threading.Thread(target=run, daemon=True).start()
        except BaseException:
            self._admission_slots.release()
            raise
        try:
            return await asyncio.wait_for(asyncio.shield(asyncio.wrap_future(future)), self.admission_timeout)
        except BaseException:
            with guard: state['stale'] = True
            if future.done(): discard_if_stale(future)
            raise

    def _start_disconnect(self, diagnosis):
        task = asyncio.create_task(asyncio.to_thread(diagnosis.disconnect))
        entry = (diagnosis, task)
        self.pending_diagnoses.append(entry)
        def completed(done):
            try:
                confirmed = done.result()
            except Exception:
                confirmed = False
            if confirmed and diagnosis.is_settled() and entry in self.pending_diagnoses:
                self.pending_diagnoses.remove(entry)
        task.add_done_callback(completed)
        return task

    async def retry_pending(self):
        for diagnosis, previous in list(self.pending_diagnoses):
            if previous.done() and diagnosis.is_settled():
                self.pending_diagnoses.remove((diagnosis, previous))
                continue
            if not previous.done() or diagnosis.state != 'pending_cancel':
                continue
            task = asyncio.create_task(asyncio.to_thread(diagnosis.retry_cancel))
            entry = (diagnosis, task)
            self.pending_diagnoses.remove((diagnosis, previous))
            self.pending_diagnoses.append(entry)
            try:
                confirmed = await asyncio.wait_for(asyncio.shield(task), 5)
            except Exception:
                confirmed = False
            if confirmed and diagnosis.is_settled() and entry in self.pending_diagnoses:
                self.pending_diagnoses.remove(entry)
        return not self.pending_diagnoses

    async def _session(self, reader, writer):
        segment = coordinator = turn = cancellation = ack_task = diagnosis = renewal_task = read_task = None
        prompt = 'Respond briefly'
        completed = False
        fixture_answer_delivered = False
        disconnect_started = False
        generation = 0
        owns_slot = False
        ack_pending = False
        sequence = 0
        checkpoint = None
        revision = 0
        try:
            message = await self._read(reader, 5)
            fixture_mode = self.fixture_answers is not None
            if fixture_mode and message.pop('fixtureOnly', None) is not True:
                raise ValueError('fixture-only handshake required')
            media = call_media(message) if self.local_video or fixture_mode else {}
            if fixture_mode and message.get('mode') != 'PHONE':
                raise ValueError('fixtures require phone mode')
            used_answers = set()
            mode = message.get('mode')
            if message.get('type') != 'open' or (not self.local_video and mode != 'PHONE'):
                raise ValueError
            opened = {'type': 'opened', 'capabilities': {'audio': True, 'video': mode == 'VIDEO'}}
            if self.diagnosis_factory:
                account, session, grant = message.get('account_id'), message.get('session_id'), message.get('grant')
                ticket = await self._issue_ticket(account, session, grant, **media)
                diagnosis = self.diagnosis_factory()
                from diagnosis_session import DiagnosisSession
                if type(diagnosis) is not DiagnosisSession:
                    raise ValueError('PCM requires a guarded diagnosis session')
                if diagnosis.authority is not self.authority:
                    raise ValueError('mismatched authority')
                started = await asyncio.wait_for(asyncio.to_thread(diagnosis.begin, account, session, grant, mode, ticket), self.completion_timeout if fixture_mode else 5)
                expires = diagnosis.grant_deadline
                prompt = started['plan']['question']
                checkpoint = getattr(diagnosis.api, 'local_diagnosis_progress', None)
                if checkpoint:
                    progress = await asyncio.to_thread(checkpoint,account,session,grant,diagnosis.operation,started['plan']['epoch'])
                    revision, prompt = progress['revision'], progress['question']
                    diagnosis.remember_local_checkpoint(progress['summary'])
                opened['question'] = prompt
            else:
                _, digest, expires = self._authorize(message)
                self.used[digest] = expires
            def expiry():
                if diagnosis:
                    with diagnosis.lock:
                        return getattr(diagnosis, 'grant_deadline', 0)
                return expires
            async def renew_periodically():
                nonlocal disconnect_started, generation
                while True:
                    await asyncio.sleep(self.renew_interval)
                    try:
                        await asyncio.wait_for(asyncio.to_thread(diagnosis.renew_grant), self.renew_timeout)
                    except asyncio.CancelledError:
                        raise
                    except Exception:
                        if not disconnect_started:
                            generation += 1
                            disconnect_started = True
                            self._start_disconnect(diagnosis)
                        writer.close()
                        return
            if diagnosis and self.renew_interval is not None:
                if self.renew_interval <= 0:
                    raise ValueError('invalid renewal interval')
                renewal_task = asyncio.create_task(renew_periodically())
            await self._send(writer, opened)

            async def finish(pcm, make_coordinator, token, cancelled):
                nonlocal generation, prompt, disconnect_started, coordinator, revision, fixture_answer_delivered
                try:
                    if token != generation:
                        return
                    try:
                        def run_if_active():
                            nonlocal coordinator
                            if cancelled.is_set():
                                return None
                            if diagnosis:
                                diagnosis.provider_request_permit()
                            if cancelled.is_set():
                                return None
                            current = make_coordinator()
                            coordinator = current
                            if cancelled.is_set():
                                current.interrupt()
                                return None
                            return current.run(pcm, prompt)
                        result = await asyncio.to_thread(run_if_active)
                        if result is None:
                            return
                    except TurnError as exc:
                        if token == generation and self.clock() < expiry():
                            await self._send(writer, {'type': 'turn_error', 'stage': exc.stage,
                                'understanding_usage': exc.understanding_usage, 'tts_usage': exc.tts_usage})
                        return
                    except Exception:
                        if token == generation and self.clock() < expiry():
                            await self._send(writer, {'type': 'turn_error'})
                        return
                    if token != generation or self.clock() >= expiry():
                        return
                    if diagnosis:
                        try:
                            # Evidence is bounded and validated by the diagnosis session.
                            await asyncio.wait_for(asyncio.to_thread(diagnosis.observe, result.evidence), self.evidence_timeout)
                            if checkpoint:
                                # Java accepts an ordinal once for this operation and epoch. No media or model text crosses this boundary.
                                progress = await asyncio.wait_for(asyncio.to_thread(checkpoint,account,session,diagnosis.grant,
                                    diagnosis.operation,started['plan']['epoch'],revision+1), self.evidence_timeout)
                                revision, prompt = progress['revision'], progress['question']
                                diagnosis.remember_local_checkpoint(progress['summary'])
                        except Exception:
                            # A timed-out worker can still write evidence later. Invalidate
                            # the diagnosis before accepting any completion or new turn.
                            generation += 1
                            if not disconnect_started:
                                disconnect_started = True
                                self._start_disconnect(diagnosis)
                            writer.close()
                            return
                    if token != generation or self.clock() >= expiry():
                        return
                    if diagnosis and not checkpoint and getattr(result, 'question', None):
                        prompt = result.question
                    for offset in range(0, len(result.audio), 24000):
                        if token != generation or self.clock() >= expiry():
                            return
                        await self._send(writer, {'type': 'audio_chunk', 'sequence': offset // 24000,
                            'data': base64.b64encode(result.audio[offset:offset + 24000]).decode()})
                    if token == generation and self.clock() < expiry():
                        await self._send(writer, {'type': 'turn_complete', 'understanding_usage': result.understanding_usage,
                                                  'tts_usage': result.tts_usage, **({'question': prompt} if checkpoint or fixture_mode else {})})
                        if fixture_mode:
                            fixture_answer_delivered = True
                except ConnectionError:
                    pass
                finally:
                    self._reserved = False

            async def acknowledge_interruption(previous, token):
                nonlocal ack_pending
                try:
                    if previous and not previous.done():
                        await asyncio.shield(previous)
                    if token == generation and self.clock() < expiry():
                        ack_pending = False
                        await self._send(writer, {'type': 'interrupted'})
                except ConnectionError:
                    pass

            while True:
                remaining = expiry() - self.clock()
                if remaining <= 0:
                    raise ValueError
                if read_task is None:
                    read_task = asyncio.create_task(self._read(reader, self.idle_timeout))
                try:
                    message = await asyncio.wait_for(asyncio.shield(read_task), remaining)
                    read_task = None
                except asyncio.TimeoutError:
                    if self.clock() < expiry():
                        continue
                    raise
                # A read may already hold a buffered message when another task
                # invalidates the diagnosis after evidence submission times out.
                if disconnect_started or self.clock() >= expiry():
                    raise ValueError
                kind = message.get('type')
                if kind == 'close' and set(message) == {'type'}:
                    generation += 1
                    if coordinator:
                        coordinator.interrupt()
                    if diagnosis:
                        disconnect_started = True
                        task = self._start_disconnect(diagnosis)
                        try:
                            confirmed = await asyncio.wait_for(asyncio.shield(task), 5)
                        except asyncio.TimeoutError:
                            confirmed = False
                        await self._send(writer, {'type': 'closed' if confirmed else 'cancel_pending'})
                    else:
                        await self._send(writer, {'type': 'closed'})
                    break
                if kind == 'complete' and diagnosis and set(message) == {'type', 'finish_request', 'report_event'} and segment is None and (turn is None or turn.done()) and not ack_pending:
                    if fixture_mode and not fixture_answer_delivered:
                        raise ValueError('complete a fixture answer first')
                    await asyncio.wait_for(asyncio.to_thread(diagnosis.complete, message['finish_request'], message['report_event']), self.completion_timeout)
                    completed = True
                    await self._send(writer, {'type': 'completed'})
                    break
                if fixture_mode and kind.startswith('pcm_'):
                    raise ValueError('fixture mode does not accept recordings')
                if kind == 'pcm_start' and set(message) == {'type', 'encoding', 'sample_rate', 'channels'} and segment is None and (turn is None or turn.done()) and not ack_pending:
                    if self._reserved:
                        raise ValueError
                    segment = PcmSegment(message['encoding'], message['sample_rate'], message['channels'])
                    self._reserved = owns_slot = True
                    sequence = 0
                elif kind == 'pcm_chunk' and set(message) == {'type', 'sequence', 'data'} and segment is not None and type(message['sequence']) is int and message['sequence'] == sequence and isinstance(message['data'], str):
                    segment.append(base64.b64decode(message['data'], validate=True))
                    sequence += 1
                elif (kind == 'pcm_end' and set(message) == {'type'} and segment is not None
                      or kind == 'fixture_answer' and fixture_mode and set(message) == {'type','answer'}):
                    if fixture_mode:
                        choice = message['answer']
                        if self._reserved or choice in used_answers or choice not in self.fixture_answers or ack_pending:
                            raise ValueError('invalid fixture answer')
                        used_answers.add(choice)
                        pcm = self.fixture_answers[choice]
                        self._reserved = True
                    else:
                        pcm = segment.take()
                        segment = None
                    make_coordinator = (lambda: self.diagnosis_coordinator_factory(diagnosis)
                                        if self.diagnosis_coordinator_factory is not None and diagnosis is not None
                                        else self.factory())
                    cancellation = threading.Event()
                    turn = asyncio.create_task(finish(pcm, make_coordinator, generation, cancellation))
                    owns_slot = False
                elif kind == 'interrupt' and set(message) == {'type'}:
                    generation += 1
                    if cancellation:
                        cancellation.set()
                    if segment is not None:
                        segment.clear()
                        segment = None
                        self._reserved = owns_slot = False
                    if coordinator:
                        coordinator.interrupt()
                    if diagnosis and turn and not turn.done():
                        # Evidence may already be in an external call. Cancel the
                        # whole diagnosis and clean late writes before reuse.
                        disconnect_started = True
                        self._start_disconnect(diagnosis)
                        await self._send(writer, {'type': 'cancel_pending'})
                        break
                    if ack_task and not ack_task.done():
                        ack_task.cancel()
                    ack_pending = True
                    ack_task = asyncio.create_task(acknowledge_interruption(turn, generation))
                else:
                    raise ValueError
        except (ValueError, TypeError, KeyError, UnicodeError, asyncio.TimeoutError, ConnectionError, json.JSONDecodeError):
            try:
                await self._send(writer, {'type': 'error'})
            except ConnectionError:
                pass
        except EOFError:
            pass
        except Exception:
            try:
                await self._send(writer, {'type': 'error'})
            except ConnectionError:
                pass
        finally:
            generation += 1
            if renewal_task:
                renewal_task.cancel()
                await asyncio.gather(renewal_task, return_exceptions=True)
            if read_task:
                read_task.cancel()
                await asyncio.gather(read_task, return_exceptions=True)
            if cancellation:
                cancellation.set()
            if ack_task and not ack_task.done():
                ack_task.cancel()
            if segment is not None:
                segment.clear()
            if coordinator:
                coordinator.interrupt()
            if diagnosis and not completed and not disconnect_started:
                self._start_disconnect(diagnosis)
            if owns_slot:
                self._reserved = False
            # Let a cooperative fake finish without cancelling the executor future.
            if turn and turn.done():
                await asyncio.gather(turn, return_exceptions=True)
