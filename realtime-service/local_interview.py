"""Loopback-only two-turn interview with synthetic audio and optional lighting advice."""
import argparse
import asyncio
import os

from java_api import JavaApi
from local_call_media import call_media
from local_practice import LocalPracticeSocket


class InterviewApi(JavaApi):
    def event(self, action, grant, payload):
        return self._request('/local-interviews/' + action, grant, payload)


async def serve(secret, port):
    api = InterviewApi(f'http://127.0.0.1:{port}', secret)
    socket = LocalPracticeSocket(secret.encode(), api, call_media, turns=2)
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
