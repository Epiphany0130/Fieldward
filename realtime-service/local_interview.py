"""Loopback-only two-turn interview with synthetic audio and optional lighting advice."""
import argparse
import asyncio
import base64
import os

from java_api import JavaApi
from local_diagnosis import fake_post
from mimo_turn import MimoTurnCoordinator
from pcm_segment import PcmSegment
from websocket_transport import WebSocketTransport


class InterviewApi(JavaApi):
    def event(self, action, grant, payload):
        return self._request('/local-interviews/' + action, grant, payload)


class LocalInterviewSocket(WebSocketTransport):
    def __init__(self, secret, api):
        super().__init__(secret, None)
        self.api = api
        self.slots = asyncio.Semaphore(4)

    async def _session(self, reader, writer):
        if self.slots.locked():
            return
        async with self.slots:
            try:
                await self.interview(reader, writer)
            except (EOFError, ConnectionError):
                pass
            except Exception:
                # A uniform error keeps grant, session and speech data out of logs.
                await self._send(writer, {'type': 'error'})

    async def interview(self, reader, writer):
        opened = await self._read(reader, 5)
        mode = opened.get('mode')
        expected = {'type', 'account_id', 'session_id', 'grant', 'mode'}
        if mode == 'VIDEO':
            expected.add('lighting')
        if (opened.get('type') != 'open' or mode not in ('PHONE', 'VIDEO')
                or set(opened) != expected or (mode == 'VIDEO' and opened['lighting'] not in ('DARK','BRIGHT','BACKLIT','EVEN'))):
            raise ValueError
        session, digest, expiry = self._authorize(opened)
        self.used[digest] = expiry
        grant = opened['grant']
        identity = {'accountId': opened['account_id'], 'sessionId': session}

        async def event(action, **extra):
            return await asyncio.to_thread(self.api.event, action, grant, {**identity, **extra})

        async def read():
            remaining = expiry - self.clock()
            if remaining <= 0:
                raise ValueError
            message = await self._read(reader, min(remaining, 90))
            if message.get('type') == 'close':
                raise EOFError
            if self.clock() >= expiry:
                raise ValueError
            return message

        admission = {'mode': mode}
        if mode == 'VIDEO':
            admission['lighting'] = opened['lighting']
        prompt = (await event('admit', **admission))['question']
        await self._send(writer, {'type': 'opened', 'question': prompt})
        for ordinal in (1, 2):
            start = await read()
            if start.get('type') != 'pcm_start':
                raise ValueError
            segment = PcmSegment(start['encoding'], start['sample_rate'], start['channels'])
            sequence = 0
            while True:
                chunk = await read()
                if chunk == {'type': 'pcm_end'}:
                    break
                if (chunk.get('type') != 'pcm_chunk' or type(chunk.get('sequence')) is not int
                        or chunk['sequence'] != sequence):
                    raise ValueError
                segment.append(base64.b64decode(chunk['data'], validate=True))
                sequence += 1
            pcm = segment.take()
            reply = await asyncio.to_thread(MimoTurnCoordinator(fake_post).run, pcm, prompt)
            samples = len(pcm) // 2
            del pcm, chunk
            prompt = (await event('turn', ordinal=ordinal, samples=samples))['question']
            await self._send(writer, {'type': 'audio_chunk', 'sequence': 0,
                                      'data': base64.b64encode(reply.audio).decode('ascii')})
            await self._send(writer, {'type': 'turn_complete', 'question': prompt,
                                      'understanding_usage': reply.understanding_usage, 'tts_usage': reply.tts_usage})
        finish = await read()
        if finish.get('type') != 'complete':
            raise ValueError
        await event('complete', **admission)
        await self._send(writer, {'type': 'completed'})


async def serve(secret, port):
    api = InterviewApi(f'http://127.0.0.1:{port}', secret)
    socket = LocalInterviewSocket(secret.encode(), api)
    try:
        listener = await socket.start()
        print(f'Local interview port: {listener.sockets[0].getsockname()[1]}', flush=True)
        await listener.serve_forever()
    finally:
        await socket.close()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--java-port', type=int, default=18080)
    args = parser.parse_args()
    secret = os.environ.get('FIELDWARD_REALTIME_SECRET', '')
    if len(secret.encode()) < 32 or not 1 <= args.java_port <= 65535:
        parser.error('configure a service secret of at least 32 bytes and a valid Java port')
    try:
        asyncio.run(serve(secret, args.java_port))
    except KeyboardInterrupt:
        pass
