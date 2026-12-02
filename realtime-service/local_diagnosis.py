"""Run the recovery-enabled local diagnosis with a synthetic planner and audio replies."""
import argparse
import asyncio
import base64
import io
import math
import os
import struct
import wave

from urllib.parse import urlencode

from java_api import JavaApi
from mimo_turn import MimoTurnCoordinator
from pcm_demo import fake_post as demo_post
from pcm_recovery_service import LocalPcmDiagnosisService


def fake_post(body, timeout, cancelled):
    if body['model'] != 'mimo-v2.5-tts':
        return demo_post(body, timeout, cancelled)
    if cancelled.is_set():
        raise InterruptedError
    rate = 24000
    frames = rate // 4
    pcm = bytearray(frames * 2)
    for index in range(frames):
        envelope = math.sin(math.pi * index / (frames - 1)) ** 2
        sample = round(3600 * envelope * math.sin(math.tau * 440 * index / rate))
        struct.pack_into('<h', pcm, 2 * index, sample)
    output = io.BytesIO()
    with wave.open(output, 'wb') as audio:
        audio.setparams((1, 2, rate, 0, 'NONE', 'not compressed'))
        audio.writeframes(pcm)
    encoded = base64.b64encode(output.getvalue()).decode('ascii')
    return {'usage': {'total_tokens': 0}, 'choices': [{'message': {'audio': {'data': encoded}}}]}


class LocalSyntheticApi(JavaApi):
    def local_diagnosis_progress(self, account, session, grant, operation, epoch, revision=None):
        if revision is None:
            query = urlencode({'accountId': account, 'operationId': operation, 'epoch': epoch})
            return self._request(f'/local-diagnosis-progress/{session}?{query}', grant)
        return self._request('/local-diagnosis-answer', grant, {'accountId': account, 'sessionId': session,
                             'operationId': operation, 'epoch': epoch, 'revision': revision})

    def provider_start(self, account, session, grant):
        return self._request('/synthetic-turn', grant, {'accountId': account, 'sessionId': session})


class SyntheticPlanner:
    def __init__(self):
        self.checkpoint_summary = ''

    def remember_checkpoint(self, summary):
        self.checkpoint_summary = summary

    def plan(self, direction, resume, route):
        return {'modules': route[:1], 'question': '请简短介绍一个练习项目。'}

    def finish(self, modules):
        return {'summary': '本地合成诊断已完成，能力仍待验证。', 'findings': [
            {'capabilityId': module, 'outcome': 'PENDING', 'highlight': '本地实验未评价能力。' + self.checkpoint_summary}
            for module in modules]}

    def clear(self):
        self.checkpoint_summary = ''


async def serve(secret, port, path):
    api = LocalSyntheticApi(f'http://127.0.0.1:{port}', secret)
    service = LocalPcmDiagnosisService(
        secret.encode(), api, lambda: MimoTurnCoordinator(fake_post), SyntheticPlanner,
        path, test_only=True, shared_admission=True, renewal_interval=120, local_video=True)
    try:
        server = await service.start()
        print(f'Local diagnosis port: {server.sockets[0].getsockname()[1]}', flush=True)
        await server.serve_forever()
    finally:
        await service.close()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--java-port', type=int, default=18080)
    parser.add_argument('--outbox', required=True, help='SQLite file in an owner-only directory')
    args = parser.parse_args()
    secret = os.environ.get('FIELDWARD_REALTIME_SECRET', '')
    if len(secret.encode()) < 32:
        parser.error('FIELDWARD_REALTIME_SECRET must contain at least 32 bytes')
    if not 1 <= args.java_port <= 65535:
        parser.error('invalid Java port')
    try:
        asyncio.run(serve(secret, args.java_port, args.outbox))
    except KeyboardInterrupt:
        pass
