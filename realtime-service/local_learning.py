"""Loopback-only single-turn topic practice with synthetic audio and private device preview."""
import argparse
import asyncio
import os

from java_api import JavaApi
from local_practice import LocalPracticeSocket


class LearningApi(JavaApi):
    def event(self, action, grant, payload):
        return self._request('/local-learning/' + action, grant, payload)


def learning_media(opened):
    if (set(opened) != {'type', 'account_id', 'session_id', 'grant', 'mode'}
            or opened['type'] != 'open' or opened['mode'] not in ('PHONE', 'VIDEO')):
        raise ValueError('invalid local learning media')
    return {'mode': opened['mode']}


async def serve(secret, port):
    api = LearningApi(f'http://127.0.0.1:{port}', secret, timeout=35)
    socket = LocalPracticeSocket(secret.encode(), api, learning_media, turns=1)
    try:
        listener = await socket.start()
        print(f'Local learning port: {listener.sockets[0].getsockname()[1]}', flush=True)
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
