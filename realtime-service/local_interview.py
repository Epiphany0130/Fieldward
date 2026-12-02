"""Loopback-only two-turn interview with synthetic audio and optional lighting advice."""
import argparse
import asyncio
import base64
import os
from pathlib import Path

from diagnosis_recovery import DiagnosisRecovery
from fixture_interview import FixtureInterview
from metered_provider import MeteredProvider
from java_api import JavaApi
from mimo_http_transport import MimoHttpTransport
from local_call_media import call_media
from local_practice import LocalPracticeSocket


class InterviewApi(JavaApi):
    def event(self, action, grant, payload):
        return self._request('/local-interviews/' + action, grant, payload)


class FixtureInterviewSocket(LocalPracticeSocket):
    """Accept only answer identifiers. Browser audio and browser documents are invalid frames."""
    def __init__(self, secret, api, post, answers):
        super().__init__(secret, api, call_media, turns=2)
        self.post, self.answers = post, answers

    async def practice(self, reader, writer):
        opened = await self._read(reader, 5)
        if opened.pop('fixtureOnly', None) is not True:
            raise ValueError('fixture-only connection required')
        admission = call_media(opened)
        session, digest, expiry = self._authorize(opened)
        self.used[digest] = expiry

        async def event(action, **data):
            return await asyncio.to_thread(self.api.event, action, opened['grant'], {
                'accountId': opened['account_id'], 'sessionId': session, **data})

        async def read():
            remaining = expiry - self.clock()
            if remaining <= 0:
                raise ValueError('expired session')
            return await self._read(reader, min(remaining, 90))

        def guarded_post(body, timeout, cancelled):
            # Check the authenticated, active Java reservation before every external request.
            self.api.event('fixture-permit', opened['grant'], {
                'accountId': opened['account_id'], 'sessionId': session})
            return self.post(body, timeout, cancelled)

        interview = FixtureInterview(guarded_post, self.answers)
        try:
            context = await event('fixture-admit', **admission)
            question = await asyncio.to_thread(interview.open, context['project'], context['target'])
            await self._send(writer, {'type': 'opened', 'question': question})
            for ordinal in (1, 2):
                msg = await read()
                if set(msg) != {'type', 'answer'} or msg['type'] != 'fixture_answer' or not isinstance(msg['answer'], str):
                    raise ValueError('invalid fixture answer')
                question = await asyncio.to_thread(interview.answer, msg['answer'])
                audio = await asyncio.to_thread(interview.followup_audio, question)
                await event('fixture-turn', ordinal=ordinal)
                if audio:
                    await self._send(writer, {'type': 'audio_chunk', 'sequence': 0,
                                              'data': base64.b64encode(audio).decode('ascii')})
                await self._send(writer, {'type': 'turn_complete', 'question': question})
            if (await read()).get('type') != 'complete':
                raise ValueError('completion required')
            await event('complete', **admission, topics=interview.topics)
            await self._send(writer, {'type': 'completed'})
        finally:
            interview.adapter.close()


async def serve(secret, port, fixtures=False, usage_path=None):
    api = InterviewApi(f'http://127.0.0.1:{port}', secret)
    journal = None
    if fixtures:
        from diagnosis_fixtures import answers_pcm
        transport = MimoHttpTransport(os.environ.get('MIMO_API_KEY'))
        answers = answers_pcm()
        if usage_path is None:
            directory = Path.home() / '.fieldward-local-interview'
            directory.mkdir(mode=0o700, exist_ok=True)
            usage_path = directory / 'usage.sqlite'
        journal = DiagnosisRecovery(str(usage_path))
        socket = FixtureInterviewSocket(secret.encode(), api, MeteredProvider(transport, journal, None), answers)
    else:
        socket = LocalPracticeSocket(secret.encode(), api, call_media, turns=2)
    try:
        listener = await socket.start()
        print(f'Local interview port: {listener.sockets[0].getsockname()[1]}', flush=True)
        await listener.serve_forever()
    finally:
        try:
            await socket.close()
        finally:
            if journal is not None:
                journal.close()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--java-port', type=int, default=18080)
    parser.add_argument('--mimo-fixtures', action='store_true', help='use MiMo only with built-in fictional interview materials')
    parser.add_argument('--usage-journal', help='fixture usage SQLite file in an existing owner-only directory')
    args = parser.parse_args()
    if args.usage_journal and not args.mimo_fixtures:
        parser.error('--usage-journal requires --mimo-fixtures')
    secret = os.environ.get('FIELDWARD_REALTIME_SECRET', '')
    if len(secret.encode()) < 32 or not 1 <= args.java_port <= 65535:
        parser.error('configure a service secret of at least 32 bytes and a valid Java port')
    try:
        asyncio.run(serve(secret, args.java_port, args.mimo_fixtures, args.usage_journal))
    except KeyboardInterrupt:
        pass
