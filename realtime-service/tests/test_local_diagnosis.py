import subprocess
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory


class LocalDiagnosisCommandTest(unittest.TestCase):
    def test_command_requires_explicit_shared_secret_before_listening(self):
        script = Path(__file__).resolve().parents[1] / 'local_diagnosis.py'
        with TemporaryDirectory() as directory:
            result = subprocess.run([sys.executable, str(script), '--outbox', directory + '/outbox'],
                                    env={}, capture_output=True, text=True, timeout=5)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('FIELDWARD_REALTIME_SECRET', result.stderr)
            self.assertFalse(Path(directory, 'outbox').exists())

class FixtureDiagnosisTest(unittest.TestCase):
    def test_only_the_matching_fictional_project_and_catalog_labels_leave_the_process(self):
        import local_diagnosis
        project = '虚构练习：用 Spring Boot 实现订单查询与创建接口，练习参数校验和数据库索引。'
        self.assertTrue(callable(getattr(local_diagnosis, 'fixture_context', None)))
        context = {'resume': '{"profile":{"name":"personal"},"experiences":[{"type":"PROJECT","context":"'+project+'"}]}',
                   'purpose':'DIAGNOSIS','directionId':'java-backend','epoch':0,'route':[
                     {'capabilityId':'sql','title':'personal','objective':'personal'},
                     {'capabilityId':'java-backend:api','title':'private'}]}
        filtered = local_diagnosis.fixture_context(context)
        self.assertEqual(filtered['resume'],project)
        self.assertNotIn('personal',str(filtered))
        self.assertNotIn('private',str(filtered))
        for changes in ({'directionId':'other'}, {'resume':'personal'}, {'route':[{'capabilityId':'private'}]}):
            with self.assertRaises(ValueError): local_diagnosis.fixture_context(dict(context, **changes))

    def test_fixture_service_requires_the_fixture_handshake_and_rejects_browser_pcm(self):
        import asyncio
        import test_websocket_transport as ws
        from test_diagnosis_session import Planner
        from test_pcm_recovery_service import RecoveryApi
        from test_transport import SECRET
        from pcm_recovery_service import LocalPcmDiagnosisService
        from test_pcm_diagnosis import FakeTurn
        async def check():
            with TemporaryDirectory() as directory:
                api = RecoveryApi()
                api.consume_grant = lambda *args, **kwargs: {'accepted': True}
                service = LocalPcmDiagnosisService(SECRET, api, FakeTurn, Planner, directory+'/outbox',
                         test_only=True, clock=lambda:100, shared_admission=True, fixture_answers={'sql-index':b'\x01\x02'})
                self.writers=[]
                self.send=ws.WebSocketTransportTest.send.__get__(self)
                try:
                    server=await service.start()
                    self.port=server.sockets[0].getsockname()[1]
                    reader,_,_=await ws.WebSocketTransportTest.connect(self)
                    self.assertEqual((await ws.WebSocketTransportTest.receive(self,reader))['type'],'error')
                    send=self.send
                    async def handshake(writer,message):
                        if message['type']=='open': message['fixtureOnly']=True
                        await send(writer,message)
                    self.send=handshake
                    reader,writer,_=await ws.WebSocketTransportTest.connect(self)
                    self.assertEqual((await ws.WebSocketTransportTest.receive(self,reader))['type'],'opened')
                    await send(writer,{'type':'pcm_start','encoding':'pcm_s16le','sample_rate':16000,'channels':1})
                    self.assertEqual((await ws.WebSocketTransportTest.receive(self,reader))['type'],'error')
                finally:
                    await service.close()
                    for writer in self.writers:
                        writer.close()
                        await writer.wait_closed()
        asyncio.run(check())
