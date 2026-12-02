"""Synthetic PCM websocket -> Python -> real Java MVC/services integration probe."""
import asyncio
import base64
import os
import pathlib
import sys
import tempfile
import time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
from java_api import JavaApi
from pcm_recovery_service import LocalPcmDiagnosisService
from test_diagnosis_session import Planner
from test_pcm_diagnosis import FakeTurn
from test_websocket_transport import WebSocketTransportTest

secret = '01234567890123456789012345678901'

class SyntheticPlanner(Planner):
    def plan(self, direction, resume, route):
        # Exercise a planner response that exceeds the unit-test frame deadline.
        time.sleep(1.2)
        return super().plan(direction, resume, route)

    def finish(self, modules):
        assert self.evidence == ['Synthetic observation']
        return super().finish(modules)

    def observe(self, evidence):
        self.evidence = list(evidence)

async def main():
    base, account, session, grant = sys.argv[1:]
    api = JavaApi(base, secret)
    with tempfile.TemporaryDirectory(prefix='fieldward-pcm-probe-') as directory:
        service = LocalPcmDiagnosisService(secret.encode(), api, FakeTurn, SyntheticPlanner,
                                          os.path.join(directory, 'outbox'), test_only=True)
        writer = None
        try:
            server = await service.start()
            port = server.sockets[0].getsockname()[1]
            reader, writer = await asyncio.open_connection('127.0.0.1', port)
            key = base64.b64encode(os.urandom(16)).decode()
            writer.write((f'GET / HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\nOrigin: http://localhost:5173\r\n\r\n').encode())
            await writer.drain()
            assert b' 101 ' in await reader.readuntil(b'\r\n\r\n')
            client = WebSocketTransportTest()
            async def send(message):
                await client.send(writer, message)

            async def receive():
                return await client.receive(reader, timeout=10)

            await send({'type': 'open', 'account_id': int(account), 'session_id': session, 'mode': 'PHONE', 'grant': grant})
            assert (await receive())['type'] == 'opened'
            await send({'type': 'pcm_start', 'encoding': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1})
            await send({'type': 'pcm_chunk', 'sequence': 0, 'data': 'AQI='})
            await send({'type': 'pcm_end'})
            audio = await receive()
            assert audio['type'] == 'audio_chunk' and audio['sequence'] == 0
            assert base64.b64decode(audio['data'], validate=True) == b'synthetic-audio'
            assert (await receive())['type'] == 'turn_complete'
            await send({'type': 'complete', 'finish_request': 'finish', 'report_event': 'report'})
            assert (await receive())['type'] == 'completed'
            assert service.recovery.db.execute('SELECT count(*) FROM staged').fetchone()[0] == 0
        finally:
            if writer is not None:
                writer.close()
                await writer.wait_closed()
            await service.close()

if __name__ == '__main__':
    asyncio.run(main())
