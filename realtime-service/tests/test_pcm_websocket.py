import asyncio
import base64
import threading
import unittest

from mimo_turn import TurnResult
from pcm_websocket import PcmWebSocketTransport
from test_transport import SECRET
from test_websocket_transport import WebSocketTransportTest


class Coordinator:
    def run(self, pcm, prompt):
        assert pcm == b'\x01\x02\x03\x04'
        return TurnResult(b'x' * 30000, {'total_tokens': 2}, {'total_tokens': 3})
    def interrupt(self):
        pass


class AdmissionTest(unittest.TestCase):
    def test_pcm_transport_refuses_java_grants_without_guarded_diagnosis(self):
        from authorization import verify_grant
        from test_transport import grant, SESSION
        transport = PcmWebSocketTransport(SECRET, Coordinator, clock=lambda: 100)
        self.assertFalse(verify_grant(transport.secret, grant(), 42, SESSION, now=100))


class PcmWebSocketTest(unittest.IsolatedAsyncioTestCase):
    async def connect(self, token=None, **kwargs):
        import hashlib, hmac
        from test_transport import grant
        from pcm_websocket import fake_pcm_secret
        body = base64.urlsafe_b64decode((token or grant()).split('.')[0] + '===')
        encode = lambda b: base64.urlsafe_b64encode(b).rstrip(b'=').decode()
        local = encode(body) + '.' + encode(hmac.new(fake_pcm_secret(SECRET), body, hashlib.sha256).digest())
        return await WebSocketTransportTest.connect(self, token=local, **kwargs)
    send = WebSocketTransportTest.send
    receive = WebSocketTransportTest.receive

    async def asyncSetUp(self):
        self.transport = PcmWebSocketTransport(SECRET, Coordinator, clock=lambda: 100)
        self.server = await self.transport.start()
        self.port = self.server.sockets[0].getsockname()[1]
        self.writers = []

    async def asyncTearDown(self):
        await self.transport.close()
        for writer in self.writers:
            writer.close()
            await writer.wait_closed()

    async def test_pcm_chunked_turn_and_usage(self):
        reader, writer, _ = await self.connect()
        self.assertEqual((await self.receive(reader))['type'], 'opened')
        await self.send(writer, {'type': 'pcm_start', 'encoding': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1})
        await self.send(writer, {'type': 'pcm_chunk', 'sequence': 0, 'data': 'AQ=='})
        await self.send(writer, {'type': 'pcm_chunk', 'sequence': 1, 'data': 'AgME'})
        await self.send(writer, {'type': 'pcm_end'})
        first, second = await self.receive(reader), await self.receive(reader)
        self.assertEqual((first['sequence'], second['sequence']), (0, 1))
        self.assertEqual(base64.b64decode(first['data']) + base64.b64decode(second['data']), b'x' * 30000)
        self.assertEqual(await self.receive(reader), {'type': 'turn_complete', 'understanding_usage': {'total_tokens': 2}, 'tts_usage': {'total_tokens': 3}})

    async def test_encoded_format_rejected(self):
        reader, writer, _ = await self.connect()
        await self.receive(reader)
        await self.send(writer, {'type': 'pcm_start', 'encoding': 'audio/webm', 'sample_rate': 16000, 'channels': 1})
        self.assertEqual((await self.receive(reader))['type'], 'error')

    async def test_interruption_discards_late_audio(self):
        started, released = threading.Event(), threading.Event()
        class Blocked:
            def run(self, pcm, prompt):
                started.set(); released.wait(2)
                return TurnResult(b'late', None, None)
            def interrupt(self): released.set()
        self.transport.factory = Blocked
        reader, writer, _ = await self.connect()
        await self.receive(reader)
        await self.send(writer, {'type': 'pcm_start', 'encoding': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1})
        await self.send(writer, {'type': 'pcm_chunk', 'sequence': 0, 'data': 'AQI='})
        await self.send(writer, {'type': 'pcm_end'})
        self.assertTrue(await asyncio.to_thread(started.wait, 1))
        await self.send(writer, {'type': 'interrupt'})
        self.assertEqual(await self.receive(reader), {'type': 'interrupted'})
        await self.send(writer, {'type': 'close'})
        self.assertEqual(await self.receive(reader), {'type': 'closed'})

    async def test_actual_coordinator_with_injected_fake_provider(self):
        import io
        import wave
        from mimo_turn import MimoTurnCoordinator
        def fake_post(body, timeout, cancelled):
            if body['model'] == 'mimo-v2.6-pro':
                data = base64.b64decode(body['messages'][0]['content'][0]['input_audio']['data'].split(',')[1])
                with wave.open(io.BytesIO(data), 'rb') as wav:
                    self.assertEqual((wav.getframerate(), wav.getnchannels(), wav.getsampwidth()), (16000, 1, 2))
                    self.assertEqual(wav.readframes(wav.getnframes()), b'\x01\x02')
                return {'usage': {'total_tokens': 7}, 'choices': [{'message': {'content': 'fake reply'}}]}
            out = io.BytesIO()
            with wave.open(out, 'wb') as wav:
                wav.setparams((1, 2, 24000, 0, 'NONE', 'not compressed')); wav.writeframes(b'\0\0')
            return {'usage': {'total_tokens': 3}, 'choices': [{'message': {'audio': {'data': base64.b64encode(out.getvalue()).decode()}}}]}
        self.transport.factory = lambda: MimoTurnCoordinator(fake_post)
        reader, writer, _ = await self.connect()
        await self.receive(reader)
        await self.send(writer, {'type': 'pcm_start', 'encoding': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1})
        await self.send(writer, {'type': 'pcm_chunk', 'sequence': 0, 'data': 'AQI='})
        await self.send(writer, {'type': 'pcm_end'})
        audio = await self.receive(reader)
        self.assertTrue(base64.b64decode(audio['data']).startswith(b'RIFF'))
        self.assertEqual(await self.receive(reader), {'type': 'turn_complete', 'understanding_usage': {'total_tokens': 7}, 'tts_usage': {'total_tokens': 3}})

    async def test_interrupt_waits_for_worker_release_before_ack_and_next_turn(self):
        started, finish = threading.Event(), threading.Event()
        class Slow:
            def run(self, pcm, prompt):
                started.set(); finish.wait(2)
                return TurnResult(b'late', None, None)
            def interrupt(self): pass
        self.transport.factory = Slow
        reader, writer, _ = await self.connect(); await self.receive(reader)
        await self.send(writer, {'type': 'pcm_start', 'encoding': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1})
        await self.send(writer, {'type': 'pcm_chunk', 'sequence': 0, 'data': 'AQI='})
        await self.send(writer, {'type': 'pcm_end'})
        self.assertTrue(await asyncio.to_thread(started.wait, 1))
        await self.send(writer, {'type': 'interrupt'})
        with self.assertRaises(asyncio.TimeoutError):
            await asyncio.wait_for(self.receive(reader), .05)
        finish.set()
        self.assertEqual(await self.receive(reader), {'type': 'interrupted'})
        await self.send(writer, {'type': 'pcm_start', 'encoding': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1})
        await self.send(writer, {'type': 'interrupt'})
        self.assertEqual(await self.receive(reader), {'type': 'interrupted'})

    async def test_interrupt_before_queued_worker_starts_never_runs_provider(self):
        from unittest.mock import patch
        gate, entered, called = asyncio.Event(), asyncio.Event(), []
        original = asyncio.to_thread
        async def queued(func, *args):
            entered.set()
            await gate.wait()
            return await original(func, *args)
        class Fake:
            def run(self, pcm, prompt): called.append(True)
            def interrupt(self): pass
        self.transport.factory = Fake
        reader, writer, _ = await self.connect(); await self.receive(reader)
        with patch('pcm_websocket.asyncio.to_thread', side_effect=queued):
            await self.send(writer, {'type': 'pcm_start', 'encoding': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1})
            await self.send(writer, {'type': 'pcm_chunk', 'sequence': 0, 'data': 'AQI='})
            await self.send(writer, {'type': 'pcm_end'})
            await asyncio.wait_for(entered.wait(), 1)
            await self.send(writer, {'type': 'interrupt'})
            with self.assertRaises(asyncio.TimeoutError):
                await asyncio.wait_for(self.receive(reader), .05)
            gate.set()
            self.assertEqual(await self.receive(reader), {'type': 'interrupted'})
        self.assertEqual(called, [])

    async def test_close_remains_responsive_during_stalled_interrupt(self):
        started, release = threading.Event(), threading.Event()
        class Stalled:
            def run(self, pcm, prompt):
                started.set(); release.wait(3)
                return TurnResult(b'late', None, None)
            def interrupt(self): pass
        self.transport.factory = Stalled
        reader, writer, _ = await self.connect(); await self.receive(reader)
        await self.send(writer, {'type': 'pcm_start', 'encoding': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1})
        await self.send(writer, {'type': 'pcm_chunk', 'sequence': 0, 'data': 'AQI='})
        await self.send(writer, {'type': 'pcm_end'})
        self.assertTrue(await asyncio.to_thread(started.wait, 1))
        try:
            await self.send(writer, {'type': 'interrupt'})
            await self.send(writer, {'type': 'close'})
            self.assertEqual(await self.receive(reader), {'type': 'closed'})
        finally:
            release.set()

    async def test_expiry_remains_responsive_during_stalled_interrupt(self):
        started, release = threading.Event(), threading.Event()
        class Stalled:
            def run(self, pcm, prompt):
                started.set(); release.wait(3)
                return TurnResult(b'late', None, None)
            def interrupt(self): pass
        self.transport.factory = Stalled
        now = [100]
        self.transport.clock = lambda: now[0]
        reader, writer, _ = await self.connect(); await self.receive(reader)
        await self.send(writer, {'type': 'pcm_start', 'encoding': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1})
        await self.send(writer, {'type': 'pcm_chunk', 'sequence': 0, 'data': 'AQI='})
        await self.send(writer, {'type': 'pcm_end'})
        self.assertTrue(await asyncio.to_thread(started.wait, 1))
        try:
            await self.send(writer, {'type': 'interrupt'})
            now[0] = 200
            await self.send(writer, {'type': 'close'})
            self.assertEqual(await self.receive(reader), {'type': 'error'})
        finally:
            release.set()

    async def test_expiry_without_further_message_during_stalled_interrupt(self):
        import time
        from test_transport import grant
        started, release = threading.Event(), threading.Event()
        class Stalled:
            def run(self, pcm, prompt):
                started.set(); release.wait(5)
                return TurnResult(b'late', None, None)
            def interrupt(self): pass
        self.transport.factory = Stalled
        self.transport.clock = time.time
        reader, writer, _ = await self.connect(token=grant(expires=int(time.time()) + 2))
        self.assertEqual((await self.receive(reader))['type'], 'opened')
        await self.send(writer, {'type': 'pcm_start', 'encoding': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1})
        await self.send(writer, {'type': 'pcm_chunk', 'sequence': 0, 'data': 'AQI='})
        await self.send(writer, {'type': 'pcm_end'})
        self.assertTrue(await asyncio.to_thread(started.wait, 1))
        try:
            await self.send(writer, {'type': 'interrupt'})
            header = await asyncio.wait_for(reader.readexactly(2), 3)
            length = header[1] & 127
            self.assertEqual(__import__('json').loads(await reader.readexactly(length)), {'type': 'error'})
            self.assertEqual(await asyncio.wait_for(reader.read(), 1), b'')
        finally:
            release.set()

    async def test_no_error_or_usage_after_expiry(self):
        from mimo_turn import TurnError
        for error in (TurnError('tts', {'total_tokens': 7}), ValueError('private')):
            started, release = threading.Event(), threading.Event()
            class Stalled:
                def run(self, pcm, prompt):
                    started.set(); release.wait(2)
                    raise error
                def interrupt(self): pass
            self.transport.factory = Stalled
            now = [100]
            self.transport.clock = lambda: now[0]
            reader, writer, _ = await self.connect(token=__import__('test_transport').grant(expires=200 + len(self.writers)))
            await self.receive(reader)
            await self.send(writer, {'type': 'pcm_start', 'encoding': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1})
            await self.send(writer, {'type': 'pcm_chunk', 'sequence': 0, 'data': 'AQI='})
            await self.send(writer, {'type': 'pcm_end'})
            self.assertTrue(await asyncio.to_thread(started.wait, 1))
            now[0] = 300
            release.set()
            with self.assertRaises(asyncio.TimeoutError):
                await asyncio.wait_for(self.receive(reader), .1)
            await self.send(writer, {'type': 'close'})
            self.assertEqual((await self.receive(reader))['type'], 'error')
