import time
import unittest
from types import SimpleNamespace

import test_websocket_transport as ws
from authorization import GrantAuthority
from diagnosis_session import DiagnosisSession
from fake_provider import FakeProvider
from pcm_websocket import PcmWebSocketTransport
from test_diagnosis_session import Api, Planner
from test_transport import SECRET


class FakeTurn:
    def run(self, pcm, prompt):
        assert pcm == b'\x01\x02'
        assert prompt == 'Question?'
        return SimpleNamespace(audio=b'synthetic-audio', evidence=['Synthetic observation'],
                               understanding_usage=None, tts_usage=None)
    def interrupt(self): pass


class PcmDiagnosisTest(unittest.IsolatedAsyncioTestCase):
    connect = ws.WebSocketTransportTest.connect
    send = ws.WebSocketTransportTest.send
    receive = ws.WebSocketTransportTest.receive

    async def asyncSetUp(self):
        self.api, self.planner, self.finished = Api(), Planner(), []
        self.planner.observe = lambda evidence: setattr(self.planner, 'evidence', evidence)
        self.authority = GrantAuthority(SECRET, clock=lambda: 100)
        def create():
            return DiagnosisSession(SECRET, self.api, FakeProvider(), self.planner,
                                    lambda account, session, grant, request, epoch: self.finished.append(request),
                                    clock=lambda: 100, authority=self.authority)
        self.transport = PcmWebSocketTransport(SECRET, FakeTurn, clock=lambda: 100,
                                               authority=self.authority, diagnosis_factory=create)
        self.server = await self.transport.start()
        self.port = self.server.sockets[0].getsockname()[1]
        self.writers = []

    async def asyncTearDown(self):
        await self.transport.close()
        for writer in self.writers:
            writer.close()
            await writer.wait_closed()

    async def connect_fixtures(self):
        from unittest.mock import patch
        from authorization import SharedGrantAuthority
        self.api.consume_grant = lambda *args, **media: {'accepted': True}
        self.transport.authority = self.authority = SharedGrantAuthority(SECRET, self.api, clock=lambda:100)
        self.transport.fixture_answers = {'first': b'\x01\x02', 'second': b'\x01\x02'}
        send = self.send
        async def fixture_handshake(writer, message):
            await send(writer, dict(message, fixtureOnly=True))
        with patch.object(self, 'send', fixture_handshake):
            reader, writer, _ = await self.connect()
        self.assertEqual((await self.receive(reader))['type'], 'opened')
        return reader, writer

    async def request_fixture_completion(self, reader, writer):
        await self.send(writer, {'type':'complete', 'finish_request':'finish', 'report_event':'report'})
        return (await self.receive(reader))['type']

    def assert_no_report_or_settlement(self):
        self.assertEqual(self.finished, [])
        self.assertFalse(any(isinstance(call, tuple) and call[0]=='report' for call in self.api.calls))

    async def test_fixture_completion_rejects_zero_answers_before_requesting_report(self):
        reader, writer = await self.connect_fixtures()
        finish_calls = []
        self.planner.finish = lambda modules: finish_calls.append(modules)
        self.assertEqual(await self.request_fixture_completion(reader,writer), 'error')
        self.assertEqual(finish_calls, [])
        self.assert_no_report_or_settlement()

    async def failed_fixture_answer(self, reader, writer):
        from mimo_turn import TurnError
        class FailedTts(FakeTurn):
            def run(self, pcm, prompt):
                raise TurnError('tts')
        self.transport.factory = FailedTts
        await self.send(writer, {'type':'fixture_answer', 'answer':'first'})
        response = await self.receive(reader)
        self.assertEqual((response['type'], response['stage']), ('turn_error','tts'))
        self.transport.factory = FakeTurn

    async def test_fixture_completion_rejects_answer_with_failed_tts(self):
        reader, writer = await self.connect_fixtures()
        await self.failed_fixture_answer(reader,writer)
        self.assertEqual(await self.request_fixture_completion(reader,writer), 'error')
        self.assert_no_report_or_settlement()

    async def test_fixture_completion_allows_success_after_an_earlier_turn_failed(self):
        reader, writer = await self.connect_fixtures()
        await self.failed_fixture_answer(reader,writer)
        await self.send(writer, {'type':'fixture_answer', 'answer':'second'})
        self.assertEqual((await self.receive(reader))['type'], 'audio_chunk')
        self.assertEqual((await self.receive(reader))['type'], 'turn_complete')
        self.assertEqual(await self.request_fixture_completion(reader,writer), 'completed')
        self.assertEqual(self.finished, ['finish'])
        self.assertEqual(sum(isinstance(call, tuple) and call[0]=='report' for call in self.api.calls), 1)

    async def test_report_after_success_still_requires_provider_authorization(self):
        reader, writer = await self.connect_fixtures()
        await self.send(writer, {'type':'fixture_answer', 'answer':'first'})
        self.assertEqual((await self.receive(reader))['type'], 'audio_chunk')
        self.assertEqual((await self.receive(reader))['type'], 'turn_complete')
        self.api.provider_start = lambda *args: {'started': False}
        self.assertEqual(await self.request_fixture_completion(reader,writer), 'error')
        self.assert_no_report_or_settlement()

    async def test_injected_turn_cannot_run_when_provider_gate_rejects(self):
        called = []
        class ExternalTurn(FakeTurn):
            def run(self, *args): called.append('provider'); return super().run(*args)
        def factory(): called.append('factory'); return ExternalTurn()
        self.transport.factory = factory
        reader, writer, _ = await self.connect()
        self.assertEqual((await self.receive(reader))['type'], 'opened')
        self.api.provider_start = lambda *args: {'started': False}
        await self.send(writer, {'type': 'pcm_start', 'encoding': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1})
        await self.send(writer, {'type': 'pcm_chunk', 'sequence': 0, 'data': 'AQI='})
        await self.send(writer, {'type': 'pcm_end'})
        self.assertEqual((await self.receive(reader))['type'], 'turn_error')
        self.assertEqual(called, [])

    async def test_completion_accepts_provider_response_after_five_seconds(self):
        import asyncio
        original = self.planner.finish
        def slow_finish(modules):
            time.sleep(5.2)
            return original(modules)
        self.planner.finish = slow_finish
        reader, writer, _ = await self.connect()
        self.assertEqual((await self.receive(reader))['type'], 'opened')
        await self.send(writer, {'type': 'complete', 'finish_request': 'finish', 'report_event': 'report'})
        await asyncio.sleep(5.3)
        self.assertEqual((await asyncio.wait_for(self.receive(reader), 7))['type'], 'completed')
        self.assertEqual(self.finished, ['finish'])

    async def test_slow_shared_admission_does_not_block_event_loop(self):
        import asyncio
        original = self.authority.issue
        def slow_issue(*args):
            time.sleep(.25)
            return original(*args)
        self.authority.issue = slow_issue
        reader, writer, _ = await self.connect()
        started = time.monotonic()
        await asyncio.sleep(.05)
        self.assertLess(time.monotonic() - started, .18)
        self.assertEqual((await self.receive(reader))['type'], 'opened')

    async def test_timed_out_admission_workers_are_bounded_and_late_tickets_discarded(self):
        import asyncio, threading
        entered, release = threading.Event(), threading.Event()
        active, discarded, guard = [0], [], threading.Lock()
        def blocked(*args):
            with guard:
                active[0] += 1
                if active[0] == 2: entered.set()
            release.wait(2)
            return object()
        self.authority.issue = blocked
        self.authority.discard = lambda ticket: discarded.append(ticket)
        self.transport.admission_timeout = .05
        first = asyncio.create_task(self.transport._issue_ticket(42, 'session', 'grant'))
        second = asyncio.create_task(self.transport._issue_ticket(42, 'session', 'grant'))
        try:
            self.assertTrue(await asyncio.to_thread(entered.wait, 1))
            results = await asyncio.gather(first, second, return_exceptions=True)
            self.assertTrue(all(isinstance(result, asyncio.TimeoutError) for result in results))
            with self.assertRaises(RuntimeError): await self.transport._issue_ticket(42, 'session', 'grant')
            self.assertEqual(active[0], 2)
        finally: release.set()
        for _ in range(100):
            if len(discarded) == 2: break
            await asyncio.sleep(.01)
        self.assertEqual(len(discarded), 2)

    async def test_cancelled_admission_discards_late_ticket(self):
        import asyncio, threading
        entered, release, discarded = threading.Event(), threading.Event(), []
        def blocked(*args):
            entered.set(); release.wait(2); return object()
        self.authority.issue = blocked
        self.authority.discard = lambda ticket: discarded.append(ticket)
        pending = asyncio.create_task(self.transport._issue_ticket(42, 'session', 'grant'))
        try:
            self.assertTrue(await asyncio.to_thread(entered.wait, 1))
            pending.cancel()
            with self.assertRaises(asyncio.CancelledError): await pending
        finally: release.set()
        for _ in range(100):
            if discarded: break
            await asyncio.sleep(.01)
        self.assertEqual(len(discarded), 1)

    async def test_completion_timeout_prevents_late_provider_from_finishing(self):
        import asyncio
        original = self.planner.finish
        def slow_finish(modules):
            time.sleep(.2)
            return original(modules)
        self.planner.finish = slow_finish
        self.transport.completion_timeout = .05
        reader, writer, _ = await self.connect()
        self.assertEqual((await self.receive(reader))['type'], 'opened')
        await self.send(writer, {'type': 'complete', 'finish_request': 'finish', 'report_event': 'report'})
        self.assertEqual((await self.receive(reader))['type'], 'error')
        await asyncio.sleep(.3)
        self.assertEqual(self.finished, [])
        self.assertFalse(any(isinstance(call, tuple) and call[0] == 'report' for call in self.api.calls))

    async def test_turn_without_evidence_still_returns_audio(self):
        from unittest.mock import patch
        observed = []
        original_observe = DiagnosisSession.observe
        def observe(session, points):
            observed.append(points)
            return original_observe(session, points)
        class EmptyTurn(FakeTurn):
            def run(self, pcm, prompt):
                result = super().run(pcm, prompt)
                result.evidence = []
                return result
        self.transport.factory = EmptyTurn
        reader, writer, _ = await self.connect()
        await self.receive(reader)
        await self.send(writer, {'type': 'pcm_start', 'encoding': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1})
        await self.send(writer, {'type': 'pcm_chunk', 'sequence': 0, 'data': 'AQI='})
        with patch.object(DiagnosisSession, 'observe', observe):
            await self.send(writer, {'type': 'pcm_end'})
            self.assertEqual((await self.receive(reader))['type'], 'audio_chunk')
            self.assertEqual((await self.receive(reader))['type'], 'turn_complete')
        self.assertEqual(observed, [[]])
        self.assertFalse(hasattr(self.planner, 'evidence'))

    async def test_periodic_renewal_keeps_connection_past_original_grant_expiry(self):
        import asyncio
        from test_transport import grant
        now = [100]
        self.authority.clock = self.transport.clock = lambda: now[0]
        original_factory = self.transport.diagnosis_factory
        def create():
            diagnosis = original_factory()
            diagnosis.clock = lambda: now[0]
            return diagnosis
        self.transport.diagnosis_factory = create
        renewed = asyncio.Event()
        loop = asyncio.get_running_loop()
        def renew(account, session, old):
            loop.call_soon_threadsafe(renewed.set)
            return grant(account=account, session=session, expires=200)
        self.api.renew_grant = renew
        self.transport.renew_interval = .05
        reader, writer, _ = await self.connect(grant(expires=101))
        self.assertEqual((await self.receive(reader))['type'], 'opened')
        await asyncio.wait_for(renewed.wait(), 1)
        await asyncio.sleep(.01)
        now[0] = 102
        await self.send(writer, {'type': 'close'})
        self.assertEqual((await self.receive(reader))['type'], 'closed')

    async def test_renewal_timeout_closes_connection_and_late_result_cannot_revive_session(self):
        import asyncio, threading
        from test_transport import grant
        now = [100]
        self.authority.clock = self.transport.clock = lambda: now[0]
        original_factory = self.transport.diagnosis_factory
        diagnoses = []
        def create():
            diagnosis = original_factory(); diagnosis.clock = lambda: now[0]
            diagnoses.append(diagnosis); return diagnosis
        self.transport.diagnosis_factory = create
        started, release = threading.Event(), threading.Event()
        def renew(account, session, old):
            started.set(); release.wait(2)
            return grant(account=account, session=session, expires=200)
        self.api.renew_grant = renew
        self.transport.renew_interval, self.transport.renew_timeout = .01, .03
        reader, writer, _ = await self.connect(grant(expires=150))
        self.assertEqual((await self.receive(reader))['type'], 'opened')
        self.assertTrue(await asyncio.to_thread(started.wait, 1))
        self.assertEqual(await asyncio.wait_for(reader.read(), 1), b'')
        release.set()
        for _ in range(50):
            if diagnoses[0].inflight == 0:
                break
            await asyncio.sleep(.01)
        self.assertNotEqual(diagnoses[0].state, 'active')
        self.assertFalse(hasattr(diagnoses[0], 'grant'))
        self.assertEqual(diagnoses[0].inflight, 0)

    async def test_equal_expiry_renewals_remain_bounded_by_interval(self):
        import asyncio
        from test_transport import grant
        calls = []
        self.api.renew_grant = lambda account, session, old: (calls.append(1) or grant(account=account, session=session, expires=200))
        self.transport.renew_interval = .05
        reader, writer, _ = await self.connect(grant(expires=200))
        self.assertEqual((await self.receive(reader))['type'], 'opened')
        await asyncio.sleep(.12)
        self.assertGreaterEqual(len(calls), 1)
        self.assertLessEqual(len(calls), 3)
        await self.send(writer, {'type': 'close'})
        self.assertEqual((await self.receive(reader))['type'], 'closed')

    async def test_disconnect_cancels_server_epoch_before_late_audio(self):
        import asyncio
        import threading
        started, release, cancelled = threading.Event(), threading.Event(), threading.Event()
        original_cancel = self.api.cancel_diagnosis
        def cancel(*args):
            result = original_cancel(*args)
            cancelled.set()
            return result
        self.api.cancel_diagnosis = cancel
        class Slow(FakeTurn):
            def run(self, pcm, prompt):
                started.set()
                release.wait(2)
                return super().run(pcm, prompt)
        self.transport.factory = Slow
        reader, writer, _ = await self.connect()
        await self.receive(reader)
        await self.send(writer, {'type': 'pcm_start', 'encoding': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1})
        await self.send(writer, {'type': 'pcm_chunk', 'sequence': 0, 'data': 'AQI='})
        await self.send(writer, {'type': 'pcm_end'})
        self.assertTrue(await asyncio.to_thread(started.wait, 1))
        writer.close()
        await writer.wait_closed()
        self.assertTrue(await asyncio.to_thread(cancelled.wait, 1))
        release.set()
        await asyncio.sleep(.05)
        self.assertFalse(hasattr(self.planner, 'evidence'))
        self.assertEqual(self.finished, [])
        self.assertEqual(await reader.read(), b'')

    async def test_expired_connection_starts_server_cancellation(self):
        import asyncio
        import threading
        cancelled = threading.Event()
        original_cancel = self.api.cancel_diagnosis
        def cancel(*args):
            result = original_cancel(*args)
            cancelled.set()
            return result
        self.api.cancel_diagnosis = cancel
        now = [100]
        self.transport.clock = lambda: now[0]
        reader, writer, _ = await self.connect()
        await self.receive(reader)
        now[0] = 300
        await self.send(writer, {'type': 'close'})
        self.assertEqual((await self.receive(reader))['type'], 'error')
        self.assertTrue(await asyncio.to_thread(cancelled.wait, 1))
        self.assertEqual(self.finished, [])

    async def test_disconnect_cancel_failure_remains_retryable_in_memory(self):
        import asyncio
        import threading
        attempted = threading.Event()
        original = self.api.cancel_diagnosis
        def unavailable(*args):
            attempted.set()
            raise OSError('offline')
        self.api.cancel_diagnosis = unavailable
        reader, writer, _ = await self.connect()
        await self.receive(reader)
        writer.close()
        await writer.wait_closed()
        self.assertTrue(await asyncio.to_thread(attempted.wait, 1))
        await asyncio.sleep(.05)
        self.assertEqual(len(self.transport.pending_diagnoses), 1)
        self.assertEqual(self.transport.pending_diagnoses[0][0].state, 'pending_cancel')
        self.api.cancel_diagnosis = original
        self.assertTrue(await self.transport.retry_pending())
        self.assertEqual(self.transport.pending_diagnoses, [])

    async def test_retry_keeps_entry_when_server_cancel_succeeds_but_cleanup_failed(self):
        import asyncio
        import threading
        attempted = threading.Event()
        original = self.api.cancel_diagnosis
        def unavailable(*args):
            attempted.set()
            raise OSError('offline')
        self.api.cancel_diagnosis = unavailable
        reader, writer, _ = await self.connect()
        await self.receive(reader)
        writer.close()
        await writer.wait_closed()
        self.assertTrue(await asyncio.to_thread(attempted.wait, 1))
        await asyncio.sleep(.05)
        diagnosis = self.transport.pending_diagnoses[0][0]
        diagnosis.cleanup_failed = True
        self.api.cancel_diagnosis = original
        self.assertFalse(await self.transport.retry_pending())
        self.assertEqual(len(self.transport.pending_diagnoses), 1)

    async def test_pending_retained_until_late_provider_cleanup_finishes(self):
        import asyncio
        import threading
        entered, release, completed = threading.Event(), threading.Event(), threading.Event()
        stored = []
        def observe(points):
            entered.set()
            release.wait(2)
            stored.extend(points)
            completed.set()
        def clear():
            if stored:
                raise OSError('late clear failed')
        self.planner.observe, self.planner.clear = observe, clear
        reader, writer, _ = await self.connect()
        await self.receive(reader)
        await self.send(writer, {'type': 'pcm_start', 'encoding': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1})
        await self.send(writer, {'type': 'pcm_chunk', 'sequence': 0, 'data': 'AQI='})
        await self.send(writer, {'type': 'pcm_end'})
        self.assertTrue(await asyncio.to_thread(entered.wait, 1))
        await self.send(writer, {'type': 'close'})
        self.assertEqual((await self.receive(reader))['type'], 'cancel_pending')
        self.assertEqual(len(self.transport.pending_diagnoses), 1)
        self.assertFalse(await self.transport.retry_pending())
        release.set()
        self.assertTrue(await asyncio.to_thread(completed.wait, 1))
        await asyncio.sleep(.05)
        self.assertEqual(len(self.transport.pending_diagnoses), 1)
        self.assertTrue(self.transport.pending_diagnoses[0][0].cleanup_failed)
        self.assertFalse(await self.transport.retry_pending())

    async def test_interrupt_during_evidence_cancels_diagnosis_and_clears_late_write(self):
        import asyncio
        import threading
        entered, release = threading.Event(), threading.Event()
        stored = []
        def observe(points):
            entered.set()
            release.wait(2)
            stored.extend(points)
        self.planner.observe = observe
        self.planner.clear = stored.clear
        reader, writer, _ = await self.connect()
        await self.receive(reader)
        await self.send(writer, {'type': 'pcm_start', 'encoding': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1})
        await self.send(writer, {'type': 'pcm_chunk', 'sequence': 0, 'data': 'AQI='})
        await self.send(writer, {'type': 'pcm_end'})
        self.assertTrue(await asyncio.to_thread(entered.wait, 1))
        await self.send(writer, {'type': 'interrupt'})
        self.assertEqual((await self.receive(reader))['type'], 'cancel_pending')
        release.set()
        for _ in range(100):
            if not self.transport.pending_diagnoses or self.transport.pending_diagnoses[0][0].is_settled():
                break
            await asyncio.sleep(.01)
        self.assertEqual(stored, [])
        self.assertEqual(self.finished, [])

    async def test_evidence_timeout_closes_and_clears_late_write(self):
        import asyncio
        import threading
        entered, release = threading.Event(), threading.Event()
        stored = []
        def observe(points):
            entered.set()
            release.wait(2)
            stored.extend(points)
        self.planner.observe, self.planner.clear = observe, stored.clear
        self.transport.evidence_timeout = .05
        reader, writer, _ = await self.connect()
        await self.receive(reader)
        await self.send(writer, {'type': 'pcm_start', 'encoding': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1})
        await self.send(writer, {'type': 'pcm_chunk', 'sequence': 0, 'data': 'AQI='})
        await self.send(writer, {'type': 'pcm_end'})
        self.assertTrue(await asyncio.to_thread(entered.wait, 1))
        self.assertEqual(await asyncio.wait_for(reader.read(), 1), b'')
        release.set()
        for _ in range(100):
            if not self.transport.pending_diagnoses or self.transport.pending_diagnoses[0][0].is_settled():
                break
            await asyncio.sleep(.01)
        self.assertEqual(stored, [])
        self.assertEqual(self.finished, [])
        self.assertTrue(any(isinstance(call, tuple) and call[0] == 'cancel' for call in self.api.calls))

    async def test_buffered_complete_after_evidence_timeout_never_reports(self):
        import asyncio
        import threading
        entered, release = threading.Event(), threading.Event()
        complete_read, allow_complete = asyncio.Event(), asyncio.Event()
        allow_cancel = asyncio.Event()
        cancel_tasks = []
        original_disconnect = self.transport._start_disconnect
        def delayed_disconnect(diagnosis):
            async def start_later():
                await allow_cancel.wait()
                await original_disconnect(diagnosis)
            task = asyncio.create_task(start_later())
            cancel_tasks.append(task)
            return task
        self.transport._start_disconnect = delayed_disconnect
        def observe(points):
            entered.set()
            release.wait(2)
        self.planner.observe = observe
        self.transport.evidence_timeout = .05
        original_read = self.transport._read
        async def gated_read(*args):
            message = await original_read(*args)
            if message.get('type') == 'complete':
                complete_read.set()
                await allow_complete.wait()
            return message
        self.transport._read = gated_read
        reader, writer, _ = await self.connect()
        await self.receive(reader)
        await self.send(writer, {'type': 'pcm_start', 'encoding': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1})
        await self.send(writer, {'type': 'pcm_chunk', 'sequence': 0, 'data': 'AQI='})
        await self.send(writer, {'type': 'pcm_end'})
        self.assertTrue(await asyncio.to_thread(entered.wait, 1))
        await self.send(writer, {'type': 'complete', 'finish_request': 'finish', 'report_event': 'event'})
        await asyncio.wait_for(complete_read.wait(), 1)
        self.assertEqual(await asyncio.wait_for(reader.read(), 1), b'')
        release.set()
        await asyncio.sleep(.05)
        allow_complete.set()
        await asyncio.sleep(.1)
        allow_cancel.set()
        await asyncio.gather(*cancel_tasks)
        self.assertEqual(self.finished, [])
        self.assertFalse(any(isinstance(call, tuple) and call[0] == 'report' for call in self.api.calls))

    async def test_audio_evidence_and_report_with_one_grant(self):
        reader, writer, _ = await self.connect()
        self.assertEqual((await self.receive(reader))['question'], 'Question?')
        await self.send(writer, {'type': 'pcm_start', 'encoding': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1})
        await self.send(writer, {'type': 'pcm_chunk', 'sequence': 0, 'data': 'AQI='})
        await self.send(writer, {'type': 'pcm_end'})
        self.assertEqual((await self.receive(reader))['type'], 'audio_chunk')
        self.assertEqual((await self.receive(reader))['type'], 'turn_complete')
        self.assertEqual(self.planner.evidence, ['Synthetic observation'])
        await self.send(writer, {'type': 'complete', 'finish_request': 'finish', 'report_event': 'event'})
        self.assertEqual((await self.receive(reader))['type'], 'completed')
        self.assertEqual(self.finished, ['finish'])
        self.assertEqual(self.api.calls[-1][0:2], ('report', 'event'))
        reader, _, _ = await self.connect()
        self.assertEqual((await self.receive(reader))['type'], 'error')
