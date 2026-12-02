"""Run the recovery-enabled local diagnosis with offline replies or explicitly enabled MiMo fixtures."""
import argparse
import asyncio
import base64
import io
import math
import os
import struct
import wave

from urllib.parse import urlencode

from diagnosis_fixtures import answers_pcm, fixture_context
from java_api import JavaApi
from mimo_http_transport import MimoHttpTransport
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


class FixtureDiagnosisApi(JavaApi):
    def context(self, account, session, grant):
        return fixture_context(super().context(account, session, grant))

    def provider_start(self, account, session, grant):
        return self._request('/local-diagnosis-fixture-start', grant, {'accountId': account, 'sessionId': session})


async def serve(secret, port, path, *, fixture_post=None):
    address = f'http://127.0.0.1:{port}'
    if fixture_post is None:
        service = LocalPcmDiagnosisService(
            secret.encode(), LocalSyntheticApi(address, secret), lambda: MimoTurnCoordinator(fake_post), SyntheticPlanner,
            path, test_only=True, shared_admission=True, renewal_interval=120, local_video=True)
    else:
        service = LocalPcmDiagnosisService(
            secret.encode(), FixtureDiagnosisApi(address, secret), None, None, path, test_only=True,
            shared_admission=True, metered_post=fixture_post, fixture_answers=answers_pcm())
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
    parser.add_argument('--mimo-fixtures', action='store_true', help='use MiMo with only the bundled fictional résumé and speech')
    args = parser.parse_args()
    secret = os.environ.get('FIELDWARD_REALTIME_SECRET', '')
    if len(secret.encode()) < 32:
        parser.error('FIELDWARD_REALTIME_SECRET must contain at least 32 bytes')
    if not 1 <= args.java_port <= 65535:
        parser.error('invalid Java port')
    key = os.environ.get('MIMO_API_KEY')
    if args.mimo_fixtures and not key:
        parser.error('MIMO_API_KEY required for the fixture experiment')
    try:
        asyncio.run(serve(secret, args.java_port, args.outbox,
                          fixture_post=MimoHttpTransport(key) if args.mimo_fixtures else None))
    except KeyboardInterrupt:
        pass
