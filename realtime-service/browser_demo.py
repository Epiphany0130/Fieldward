"""Manual loopback demo. Generates ephemeral fake grants; never use in deployment."""
import asyncio
import base64
import hashlib
import hmac
import secrets
import time
import uuid

from fake_provider import FakeProvider
from websocket_transport import WebSocketTransport


def token(secret, session):
    body = f'1:{session}:{int(time.time()) + 60}'.encode()
    encode = lambda value: base64.urlsafe_b64encode(value).rstrip(b'=').decode()
    return encode(body) + '.' + encode(hmac.new(secret, body, hashlib.sha256).digest())


async def main():
    secret = secrets.token_bytes(32)
    transport = WebSocketTransport(secret, FakeProvider())
    server = await transport.start()
    print(f'Local fake server port: {server.sockets[0].getsockname()[1]}', flush=True)
    print('Press Enter for a fresh session and test grant; Ctrl-C to stop.', flush=True)
    try:
        while True:
            line = await asyncio.to_thread(input)
            session = str(uuid.uuid4())
            print(f'Account: 1\nSession: {session}\nGrant: {token(secret, session)}', flush=True)
    except (EOFError, KeyboardInterrupt):
        pass
    finally:
        await transport.close()


if __name__ == '__main__':
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass
