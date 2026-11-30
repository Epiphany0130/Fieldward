import base64
import unittest

import test_websocket_transport as ws
from test_transport import SECRET, SESSION, grant
from authorization import GrantAuthority
from video_socket import VideoSocket


class VideoSocketTest(unittest.IsolatedAsyncioTestCase):
    connect = ws.WebSocketTransportTest.connect
    send = ws.WebSocketTransportTest.send
    receive = ws.WebSocketTransportTest.receive

    async def asyncTearDown(self):
        await self.transport.close()
        for writer in self.writers:
            writer.close()
            await writer.wait_closed()

    async def asyncSetUp(self):
        self.transport = VideoSocket(SECRET, GrantAuthority(SECRET, clock=lambda: 100), clock=lambda: 100)
        self.server = await self.transport.start()
        self.port = self.server.sockets[0].getsockname()[1]
        self.writers = []

    async def test_video(self):
        reader, writer, _ = await self.connect()
        self.assertEqual((await self.receive(reader))['type'], 'opened')
        await self.send(writer, {'type': 'frame', 'width': 1, 'height': 1, 'data': base64.b64encode(b'abc').decode()})
        self.assertEqual((await self.receive(reader))['type'], 'error')  # PHONE

    async def test_video_advice_and_rate_limit(self):
        # connect() opens PHONE; send a separate VIDEO open over the same handshake.
        import asyncio, os
        reader, writer = await asyncio.open_connection('127.0.0.1', self.port)
        self.writers.append(writer)
        key = base64.b64encode(os.urandom(16)).decode()
        writer.write((f'GET / HTTP/1.1\r\nHost: 127.0.0.1:{self.port}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\nOrigin: http://localhost:5173\r\n\r\n').encode())
        await writer.drain()
        await reader.readuntil(b'\r\n\r\n')
        await self.send(writer, {'type': 'open', 'account_id': 42, 'session_id': SESSION, 'mode': 'VIDEO', 'grant': grant()})
        self.assertTrue((await self.receive(reader))['capabilities']['video'])
        frame = {'type': 'frame', 'width': 1, 'height': 1, 'data': base64.b64encode(b'abc').decode()}
        await self.send(writer, frame)
        self.assertEqual((await self.receive(reader))['type'], 'advice')
        await self.send(writer, frame)
        self.assertEqual((await self.receive(reader))['type'], 'error')
