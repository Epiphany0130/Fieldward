"""Test-only loopback WebSocket adapter; not a production WebSocket server."""
import asyncio
import base64
import hashlib
import json
from urllib.parse import urlsplit

from transport import MAX_FRAME, RealtimeTransport


class WebSocketTransport(RealtimeTransport):
    async def _accept(self, reader, writer):
        task = asyncio.current_task()
        self.tasks.add(task)
        self.writers.add(writer)
        try:
            request = await asyncio.wait_for(reader.readuntil(b'\r\n\r\n'), 5)
            if len(request) > 8192:
                raise ValueError
            lines = request.decode('ascii').split('\r\n')
            if lines[0] != 'GET / HTTP/1.1':
                raise ValueError
            headers = {}
            for line in lines[1:]:
                if not line:
                    continue
                name, value = line.split(':', 1)
                name = name.strip().lower()
                if name in headers:
                    raise ValueError
                headers[name] = value.strip()
            origin = urlsplit(headers.get('origin', ''))
            if (origin.scheme != 'http' or origin.hostname not in ('localhost', '127.0.0.1')
                    or origin.username or origin.password or origin.path or origin.query or origin.fragment
                    or headers.get('upgrade', '').lower() != 'websocket'
                    or 'upgrade' not in [v.strip().lower() for v in headers.get('connection', '').split(',')]
                    or headers.get('sec-websocket-version') != '13'):
                raise ValueError
            key = headers['sec-websocket-key']
            if len(base64.b64decode(key, validate=True)) != 16:
                raise ValueError
            accept = base64.b64encode(hashlib.sha1((key + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').encode()).digest())
            writer.write(b'HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ' + accept + b'\r\n\r\n')
            await writer.drain()
            await super()._accept(reader, writer)
        except (ValueError, KeyError, UnicodeError, asyncio.TimeoutError, asyncio.IncompleteReadError, asyncio.LimitOverrunError, ConnectionError):
            if not writer.is_closing():
                writer.write(b'HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n')
                try:
                    await writer.drain()
                except ConnectionError:
                    pass
        finally:
            self.tasks.discard(task)
            self.writers.discard(writer)
            writer.close()
            try:
                await writer.wait_closed()
            except ConnectionError:
                pass

    async def _send(self, writer, data):
        payload = json.dumps(data, separators=(',', ':')).encode()
        length = len(payload)
        if length < 126:
            header = bytes([0x81, length])
        elif length <= 65535:
            header = bytes([0x81, 126]) + length.to_bytes(2, 'big')
        else:
            header = bytes([0x81, 127]) + length.to_bytes(8, 'big')
        writer.write(header + payload)
        await writer.drain()

    async def _read(self, reader, timeout):
        async def read():
            header = await reader.readexactly(2)
            if header[0] == 0x88:
                raise EOFError
            if header[0] != 0x81 or not header[1] & 0x80:
                raise ValueError
            length = header[1] & 127
            if length == 126:
                length = int.from_bytes(await reader.readexactly(2), 'big')
            elif length == 127:
                length = int.from_bytes(await reader.readexactly(8), 'big')
            if length > MAX_FRAME:
                raise ValueError
            mask = await reader.readexactly(4)
            raw = await reader.readexactly(length)
            value = json.loads(bytes(b ^ mask[i % 4] for i, b in enumerate(raw)))
            if not isinstance(value, dict):
                raise ValueError
            return value
        try:
            return await asyncio.wait_for(read(), timeout)
        except asyncio.IncompleteReadError:
            raise EOFError from None
