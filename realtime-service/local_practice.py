"""Loopback PCM sessions with fixed turn limits and no media persistence."""
import asyncio
import base64

from local_diagnosis import fake_post
from mimo_turn import MimoTurnCoordinator
from pcm_segment import PcmSegment
from websocket_transport import WebSocketTransport


class LocalPracticeSocket(WebSocketTransport):
    def __init__(self, secret, api, media, turns):
        super().__init__(secret, None)
        self.api = api
        self.media = media
        self.turns = turns
        self.slots = asyncio.Semaphore(4)

    async def _session(self, reader, writer):
        if self.slots.locked():
            return
        async with self.slots:
            try:
                await self.practice(reader, writer)
            except (EOFError, ConnectionError):
                pass
            except Exception:
                # A uniform error keeps grant, session and speech data out of logs.
                await self._send(writer, {'type': 'error'})

    async def practice(self, reader, writer):
        opened = await self._read(reader, 5)
        admission = self.media(opened)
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

        prompt = (await event('admit', **admission))['question']
        await self._send(writer, {'type': 'opened', 'question': prompt})
        for ordinal in range(1, self.turns + 1):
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
