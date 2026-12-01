"""Loopback-only fake transport for integration tests, not a production media server.

Frames are newline-delimited JSON. Media is deliberately discarded by the fake
provider; neither payloads nor grants are logged or persisted.
"""
import asyncio
import base64
import hashlib
import json
import time
import uuid

from authorization import verify_grant

MAX_FRAME = 65536
MAX_GRANT_LIFETIME = 300


class RealtimeTransport:
    def __init__(self, secret, provider, clock=time.time, authority=None):
        if not isinstance(secret, bytes) or len(secret) < 32:
            raise ValueError('a secret of at least 32 bytes is required')
        from fake_provider import FakeProvider
        if provider is not None and type(provider) is not FakeProvider:
            raise ValueError('unguarded transport permits only the in-memory fake provider')
        self.secret, self.provider, self.clock = secret, provider, clock
        self.authority = authority
        self.used = {}  # grant digests and expiry only; process-local replay protection
        self.idle_timeout = 30
        self.server = None
        self.tasks = set()
        self.writers = set()

    async def start(self, port=0):
        self.server = await asyncio.start_server(self._accept, '127.0.0.1', port, limit=MAX_FRAME)
        return self.server

    async def close(self):
        if self.server:
            self.server.close()
        for writer in list(self.writers):
            writer.close()
        tasks = list(self.tasks)
        for task in tasks:
            task.cancel()
        if tasks:
            await asyncio.gather(*tasks, return_exceptions=True)
        if self.server:
            await self.server.wait_closed()
        self.used.clear()

    async def _send(self, writer, data):
        writer.write(json.dumps(data, separators=(',', ':')).encode() + b'\n')
        await writer.drain()

    async def _read(self, reader, timeout):
        raw = await asyncio.wait_for(reader.readline(), timeout=timeout)
        if not raw:
            raise EOFError
        if len(raw) > MAX_FRAME or not raw.endswith(b'\n'):
            raise ValueError
        value = json.loads(raw)
        if not isinstance(value, dict):
            raise ValueError
        return value

    def _authorize(self, message):
        account, session, token = message.get('account_id'), message.get('session_id'), message.get('grant')
        if self.authority is not None:
            ticket = self.authority.issue(account, session, token)
            expires = self.authority.consume(ticket, account, session, token)
            body = base64.urlsafe_b64decode(token.split('.')[0] + '===')
            return str(uuid.UUID(session)), hashlib.sha256(body).digest(), expires
        if type(account) is not int or account <= 0 or not isinstance(session, str) or not isinstance(token, str):
            raise ValueError
        session = str(uuid.UUID(session))
        now = self.clock()
        if not verify_grant(self.secret, token, account, session, now=now):
            raise ValueError
        body = base64.urlsafe_b64decode(token.split('.')[0] + '===').decode('ascii')
        expires = int(body.split(':')[2])
        if expires - now > MAX_GRANT_LIFETIME:
            raise ValueError
        self.used = {key: expiry for key, expiry in self.used.items() if expiry > now}
        digest = hashlib.sha256(body.encode('ascii')).digest()
        if digest in self.used:
            raise ValueError
        return session, digest, expires

    async def _accept(self, reader, writer):
        await self._session(reader, writer)

    async def _session(self, reader, writer):
        task = asyncio.current_task()
        self.tasks.add(task)
        self.writers.add(writer)
        session = None
        try:
            message = await self._read(reader, 5)
            if message.get('type') != 'open':
                raise ValueError
            candidate, digest, expires = self._authorize(message)
            capabilities = self.provider.open(candidate, message.get('mode'))
            session = candidate
            self.used[digest] = expires
            await self._send(writer, {'type': 'opened', 'capabilities': capabilities})
            sequence = 0
            while True:
                remaining = expires - self.clock()
                if remaining <= 0:
                    raise ValueError
                message = await self._read(reader, min(remaining, self.idle_timeout))
                if self.clock() >= expires:
                    raise ValueError
                if message.get('type') == 'close' and set(message) == {'type'}:
                    await self._send(writer, {'type': 'closed'})
                    break
                if (set(message) != {'type', 'sequence', 'data'} or message['type'] != 'media'
                        or type(message['sequence']) is not int or message['sequence'] != sequence
                        or not isinstance(message['data'], str)):
                    raise ValueError
                media = base64.b64decode(message['data'], validate=True)
                self.provider.cache(session, media, None)
                del media, message
                await self._send(writer, {'type': 'ack', 'sequence': sequence})
                sequence += 1
        except EOFError:
            pass
        except (ValueError, TypeError, KeyError, UnicodeError, asyncio.TimeoutError, ConnectionError, json.JSONDecodeError):
            try:
                await self._send(writer, {'type': 'error'})
            except ConnectionError:
                pass
        finally:
            if session is not None:
                self.provider.close(session)
            self.writers.discard(writer)
            writer.close()
            try:
                await writer.wait_closed()
            except ConnectionError:
                pass
            self.tasks.discard(task)
