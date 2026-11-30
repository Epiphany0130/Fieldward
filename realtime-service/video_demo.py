"""Local synthetic-video-only demo; never expose or deploy."""
import asyncio
import secrets
import time
import uuid
from authorization import GrantAuthority
from browser_demo import token
from video_socket import VideoSocket

async def main():
    secret = secrets.token_bytes(32)
    service = VideoSocket(secret, GrantAuthority(secret), time.time)
    server = await service.start()
    print(f'Local fake video server port: {server.sockets[0].getsockname()[1]}', flush=True)
    print('Press Enter for a fresh grant; Ctrl-C to stop.', flush=True)
    try:
        while True:
            await asyncio.to_thread(input)
            session = str(uuid.uuid4())
            print(f'Account: 1\nSession: {session}\nGrant: {token(secret, session)}', flush=True)
    except (EOFError, KeyboardInterrupt):
        pass
    finally:
        await service.close()

if __name__ == '__main__':
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass
