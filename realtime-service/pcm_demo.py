"""Loopback-only PCM experiment with synthetic provider responses; no network provider."""
import asyncio
import base64
import io
import secrets
import uuid
import wave

from browser_demo import token
from mimo_turn import MimoTurnCoordinator
from pcm_websocket import PcmWebSocketTransport, fake_pcm_secret
import time


def fake_post(body, timeout, cancelled):
    if cancelled.is_set():
        raise InterruptedError
    if body['model'] == 'mimo-v2.6-pro':
        return {'usage': {'total_tokens': 0}, 'choices': [{'message': {'content': 'Synthetic response.'}}]}
    audio = io.BytesIO()
    with wave.open(audio, 'wb') as wav:
        wav.setparams((1, 2, 24000, 0, 'NONE', 'not compressed'))
        wav.writeframes(b'\0\0' * 2400)
    return {'usage': {'total_tokens': 0}, 'choices': [{'message': {'audio': {'data': base64.b64encode(audio.getvalue()).decode()}}}]}


async def main():
    secret = secrets.token_bytes(32)
    transport = PcmWebSocketTransport(secret, lambda: MimoTurnCoordinator(fake_post), clock=time.time)
    server = await transport.start()
    print(f'Local fake PCM server port: {server.sockets[0].getsockname()[1]}', flush=True)
    print('Press Enter for a fresh grant; Ctrl-C to stop.', flush=True)
    try:
        while True:
            await asyncio.to_thread(input)
            session = str(uuid.uuid4())
            print(f'Account: 1\nSession: {session}\nGrant: {token(fake_pcm_secret(secret), session)}', flush=True)
    except (EOFError, KeyboardInterrupt):
        pass
    finally:
        await transport.close()


if __name__ == '__main__':
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass
