import asyncio
import base64
import json
import os
import unittest

from fake_provider import FakeProvider
from test_transport import SECRET, SESSION, grant
from websocket_transport import WebSocketTransport


class WebSocketTransportTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.provider = FakeProvider()
        self.transport = WebSocketTransport(SECRET, self.provider, clock=lambda: 100)
        self.server = await self.transport.start()
        self.port = self.server.sockets[0].getsockname()[1]
        self.writers = []

    async def asyncTearDown(self):
        await self.transport.close()
        for writer in self.writers:
            writer.close()
            await writer.wait_closed()

    async def connect(self, token=None, origin='http://localhost:5173'):
        reader, writer = await asyncio.open_connection('127.0.0.1', self.port)
        self.writers.append(writer)
        key = base64.b64encode(os.urandom(16)).decode()
        writer.write((f'GET / HTTP/1.1\r\nHost: 127.0.0.1:{self.port}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\nOrigin: {origin}\r\n\r\n').encode())
        await writer.drain()
        headers = await reader.readuntil(b'\r\n\r\n')
        if b' 101 ' in headers:
            await self.send(writer, {'type': 'open', 'account_id': 42, 'session_id': SESSION, 'mode': 'PHONE', 'grant': token or grant()})
        return reader, writer, headers

    async def send(self, writer, message):
        payload = json.dumps(message).encode()
        mask = os.urandom(4)
        size = len(payload)
        header = bytes([0x81, 0x80 | size]) if size < 126 else bytes([0x81, 0xfe]) + size.to_bytes(2, 'big')
        writer.write(header + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(payload)))
        await writer.drain()

    async def receive(self, reader, timeout=1):
        return await asyncio.wait_for(WebSocketTransportTest.read_frame(reader), timeout)

    @staticmethod
    async def read_frame(reader):
        header = await reader.readexactly(2)
        length = header[1] & 127
        if length == 126:
            length = int.from_bytes(await reader.readexactly(2), 'big')
        return json.loads(await reader.readexactly(length))

    async def test_media_disconnect_replay_and_fresh_reconnect(self):
        reader, writer, headers = await self.connect()
        self.assertIn(b' 101 ', headers)
        self.assertEqual((await self.receive(reader))['type'], 'opened')
        await self.send(writer, {'type': 'media', 'sequence': 0, 'data': 'c2VjcmV0'})
        self.assertEqual(await self.receive(reader), {'type': 'ack', 'sequence': 0})
        self.assertNotIn('secret', repr(self.provider.sessions))
        writer.close()
        await writer.wait_closed()
        await asyncio.wait_for(reader.read(), 1)
        await asyncio.sleep(0.02)
        self.assertEqual(self.provider.sessions, {})
        reader, _, _ = await self.connect()
        self.assertEqual((await self.receive(reader))['type'], 'error')
        reader, writer, _ = await self.connect(grant(expires=201))
        self.assertEqual((await self.receive(reader))['type'], 'opened')
        await self.send(writer, {'type': 'close'})
        self.assertEqual((await self.receive(reader))['type'], 'closed')
        await asyncio.wait_for(reader.read(), 1)
        self.assertEqual(self.provider.sessions, {})

    async def test_rejects_nonlocal_origin(self):
        reader, _, headers = await self.connect(origin='https://evil.example')
        self.assertNotIn(b' 101 ', headers)
        self.assertEqual(await reader.read(), b'')
        self.assertEqual(self.provider.sessions, {})

class WebSocketFrameEncodingTest(unittest.IsolatedAsyncioTestCase):
    async def test_send_uses_websocket_64_bit_length_for_large_messages(self):
        class Writer:
            def __init__(self): self.data = b""
            def write(self, data): self.data += data
            async def drain(self): pass
        writer = Writer()
        message = {"type": "message", "text": "x" * 65536}
        await WebSocketTransport(SECRET, FakeProvider())._send(writer, message)
        self.assertEqual(writer.data[:2], bytes([0x81, 127]))
        length = int.from_bytes(writer.data[2:10], "big")
        self.assertEqual(length, len(writer.data) - 10)
        self.assertEqual(json.loads(writer.data[10:]), message)
