import asyncio
import base64
import hashlib
import hmac
import json
import unittest
from unittest.mock import patch
import uuid

from fake_provider import FakeProvider
from transport import RealtimeTransport

SECRET = b'01234567890123456789012345678901'
SESSION = str(uuid.uuid4())

class ProviderAdmissionTest(unittest.TestCase):
    def test_non_fake_provider_is_rejected_by_unguarded_transport(self):
        class ExternalProvider:
            def open(self, *args): raise AssertionError('must not be called')
        with self.assertRaises(ValueError):
            RealtimeTransport(SECRET, ExternalProvider())

def grant(account=42, session=SESSION, expires=200):
    body = f'{account}:{session}:{expires}'.encode()
    enc = lambda value: base64.urlsafe_b64encode(value).rstrip(b'=').decode()
    return enc(body) + '.' + enc(hmac.new(SECRET, body, hashlib.sha256).digest())

class TransportTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.now = 100
        self.provider = FakeProvider()
        self.transport = RealtimeTransport(SECRET, self.provider, clock=lambda: self.now)
        self.server = await self.transport.start()
        self.port = self.server.sockets[0].getsockname()[1]
        self.writers = []

    async def asyncTearDown(self):
        for writer in self.writers:
            writer.close()
            await writer.wait_closed()
        await self.transport.close()

    async def connect(self, token=None, account=42, session=SESSION):
        reader, writer = await asyncio.open_connection('127.0.0.1', self.port)
        self.writers.append(writer)
        await self.send(writer, {'type':'open', 'account_id':account, 'session_id':session, 'mode':'PHONE', 'grant':token or grant()})
        return reader, writer, await self.receive(reader)

    async def send(self, writer, message):
        writer.write(json.dumps(message).encode() + b'\n')
        await writer.drain()

    async def receive(self, reader):
        return json.loads(await asyncio.wait_for(reader.readline(), 1))

    async def test_order_privacy_and_close(self):
        reader, writer, opened = await self.connect()
        self.assertEqual(opened['type'], 'opened')
        await self.send(writer, {'type':'media', 'sequence':0, 'data':'c2VjcmV0'})
        self.assertEqual(await self.receive(reader), {'type':'ack', 'sequence':0})
        self.assertNotIn('secret', repr(self.provider.sessions))
        await self.send(writer, {'type':'media', 'sequence':2, 'data':'c2VjcmV0'})
        self.assertEqual((await self.receive(reader))['type'], 'error')
        self.assertEqual(await reader.read(), b'')
        self.assertEqual(self.provider.sessions, {})

    async def test_bad_auth_replay_and_reconnect(self):
        reader, _, result = await self.connect(account=43)
        self.assertEqual(result['type'], 'error')
        self.assertEqual(await reader.read(), b'')
        reader, writer, result = await self.connect()
        self.assertEqual(result['type'], 'opened')
        writer.close()
        await writer.wait_closed()
        self.assertEqual(await reader.read(), b'')
        await asyncio.sleep(0.02)
        self.assertEqual(self.provider.sessions, {})
        _, _, result = await self.connect()
        self.assertEqual(result['type'], 'error')
        reader2, writer2, result = await self.connect(grant(expires=201))
        self.assertEqual(result['type'], 'opened')
        await self.send(writer2, {'type':'close'})
        self.assertEqual((await self.receive(reader2))['type'], 'closed')

    async def test_expired_and_wrong_session_grants(self):
        for token, session in [(grant(expires=100), SESSION), (grant(), str(uuid.uuid4()))]:
            reader, _, result = await self.connect(token, session=session)
            self.assertEqual(result['type'], 'error')
            self.assertEqual(await reader.read(), b'')

    async def test_shutdown_closes_active_connection(self):
        reader, _, result = await self.connect()
        self.assertEqual(result['type'], 'opened')
        await self.transport.close()
        self.assertEqual(await reader.read(), b'')
        self.assertEqual(self.provider.sessions, {})

    async def test_long_lived_grant_rejected(self):
        reader, _, result = await self.connect(grant(expires=401))
        self.assertEqual(result['type'], 'error')
        self.assertEqual(await reader.read(), b'')

    async def test_expiry_while_waiting_discards_frame(self):
        reader, writer, result = await self.connect()
        self.assertEqual(result['type'], 'opened')
        self.now = 200
        with patch.object(self.provider, 'cache', wraps=self.provider.cache) as cache:
            await self.send(writer, {'type':'media', 'sequence':0, 'data':'c2VjcmV0'})
            self.assertEqual((await self.receive(reader))['type'], 'error')
            cache.assert_not_called()
        self.assertEqual(await reader.read(), b'')
        self.assertEqual(self.provider.sessions, {})

    async def test_malformed_frame_cleans_up(self):
        reader, writer, _ = await self.connect()
        writer.write(b'{invalid json}\n')
        await writer.drain()
        self.assertEqual((await self.receive(reader))['type'], 'error')
        self.assertEqual(await reader.read(), b'')
        self.assertEqual(self.provider.sessions, {})

    async def test_oversized_frame_cleans_up(self):
        reader, writer, _ = await self.connect()
        writer.write(b'x' * 65537 + b'\n')
        await writer.drain()
        self.assertEqual((await self.receive(reader))['type'], 'error')
        self.assertEqual(await reader.read(), b'')
        self.assertEqual(self.provider.sessions, {})

    async def test_idle_connection_cleans_up(self):
        self.transport.idle_timeout = 0.02
        reader, _, _ = await self.connect()
        self.assertEqual((await self.receive(reader))['type'], 'error')
        self.assertEqual(await reader.read(), b'')
        self.assertEqual(self.provider.sessions, {})
