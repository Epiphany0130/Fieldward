import asyncio
import os
import tempfile
import unittest
import uuid

from diagnosis_recovery import DiagnosisRecovery
from test_diagnosis_session import Api, Planner
from test_pcm_diagnosis import FakeTurn
from test_websocket_transport import WebSocketTransportTest
from test_transport import SECRET


class RecoveryApi(Api):
    def __init__(self):
        super().__init__()
        self.cancelled = []
        self.fail = False
        self.provider_starts = []
    def provider_start(self, account, session, grant):
        self.provider_starts.append((account, session, grant))
        return {'started': True}
    def finish_diagnosis(self, *args):
        pass
    def register_diagnosis_operation(self, account, session, grant, operation):
        self.registered = (account, session, operation)
        return {'epoch': 0}
    def cancel_diagnosis_operation(self, account, session, operation):
        self.cancelled.append((account, session, operation))
        if self.fail:
            raise OSError('unavailable')
        return {'cancelled': True}


class StartupTest(unittest.IsolatedAsyncioTestCase):
    async def test_injected_planner_factory_is_not_called_before_gate(self):
        from pcm_recovery_service import LocalPcmDiagnosisService
        class Denied(RecoveryApi):
            def provider_start(self, *args): return {'started': False}
        called = []
        with tempfile.TemporaryDirectory() as directory:
            service = LocalPcmDiagnosisService(SECRET, Denied(), FakeTurn, lambda: called.append('planner'),
                      os.path.join(directory, 'outbox'), test_only=True, clock=lambda: 100)
            self.writers = []
            self.send = WebSocketTransportTest.send.__get__(self)
            self.receive = WebSocketTransportTest.receive.__get__(self)
            try:
                server = await service.start(); self.port = server.sockets[0].getsockname()[1]
                reader, writer, _ = await WebSocketTransportTest.connect(self)
                self.assertEqual((await self.receive(reader))['type'], 'error')
                self.assertEqual(called, [])
            finally:
                await service.close()
                for writer in self.writers: writer.close(); await writer.wait_closed()
    async def test_local_service_can_opt_in_to_shared_grant_admission(self):
        from authorization import SharedGrantAuthority
        from pcm_recovery_service import LocalPcmDiagnosisService
        with tempfile.TemporaryDirectory() as directory:
            service = LocalPcmDiagnosisService(SECRET, RecoveryApi(), FakeTurn, Planner,
                       os.path.join(directory, 'outbox'), test_only=True, shared_admission=True)
            self.assertIsInstance(service.authority, SharedGrantAuthority)
            await service.close()
    async def test_websocket_atomic_http_timeout_recovers_same_committed_report(self):
        import json, threading, time
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
        from java_api import JavaApi
        from pcm_recovery_service import LocalPcmDiagnosisService
        from test_transport import grant
        lock, events, committed, late_response = threading.Lock(), [], {}, threading.Event()
        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args): pass
            def reply(self, value):
                data = json.dumps(value).encode(); self.send_response(200); self.end_headers()
                try: self.wfile.write(data)
                except (BrokenPipeError, ConnectionResetError): pass
            def do_GET(self):
                self.reply({'purpose':'DIAGNOSIS','directionId':'java','resume':'synthetic', 'epoch':0, 'route':[{'capabilityId':'java:core'}]})
            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
                with lock: events.append((self.path, body))
                if self.path.endswith('/diagnosis-register'): self.reply({'epoch':0}); return
                if self.path.endswith('/provider-start'): self.reply({'started':True}); return
                if self.path.endswith('/diagnosis-complete'):
                    with lock: committed.update(body)
                    time.sleep(.2)
                    self.reply({'sessionId':body['sessionId']}); late_response.set(); return
                if self.path.endswith('/diagnosis-recover-complete'):
                    with lock:
                        original = dict(committed)
                    expected = {k:v for k,v in body.items() if k != 'operationId'}
                    if expected != original: self.send_error(409); return
                    self.reply({'sessionId':body['sessionId']}); return
                self.send_error(404)
        http = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        server_thread = threading.Thread(target=http.serve_forever, daemon=True); server_thread.start()
        self.writers = []
        self.send = WebSocketTransportTest.send.__get__(self)
        self.receive = WebSocketTransportTest.receive.__get__(self)
        try:
            with tempfile.TemporaryDirectory() as directory:
                api = JavaApi(f'http://127.0.0.1:{http.server_port}', 'service-secret', timeout=.05)
                service = LocalPcmDiagnosisService(SECRET, api, FakeTurn, Planner, os.path.join(directory,'outbox'), test_only=True, clock=lambda:100, retry_interval=.02)
                listener = await service.start(); self.port = listener.sockets[0].getsockname()[1]
                try:
                    reader, writer, _ = await WebSocketTransportTest.connect(self, grant(expires=200))
                    self.assertEqual((await self.receive(reader))['type'], 'opened')
                    await self.send(writer, {'type':'complete','finish_request':'finish','report_event':'event'})
                    self.assertEqual((await self.receive(reader))['type'], 'error')
                    for _ in range(100):
                        with lock: recovered = any(path.endswith('/diagnosis-recover-complete') for path, _ in events)
                        if recovered and not service.recovery.recoverable: break
                        await asyncio.sleep(.01)
                    self.assertTrue(recovered)
                    self.assertFalse(service.recovery.recoverable)
                    self.assertTrue(await asyncio.to_thread(late_response.wait, 1))
                    with lock: observed = list(events)
                    self.assertEqual(sum(path.endswith('/diagnosis-complete') for path, _ in observed), 1)
                    self.assertFalse(any(path.endswith('/diagnosis-cancel-operation') for path, _ in observed))
                    self.assertEqual(service.recovery.db.execute('SELECT count(*) FROM staged').fetchone()[0], 0)
                finally:
                    await service.close()
                    for writer in self.writers: writer.close(); await writer.wait_closed()
        finally:
            await asyncio.to_thread(http.shutdown); http.server_close(); server_thread.join()
    async def test_deferred_report_retries_in_running_service_after_network_returns(self):
        from pcm_recovery_service import LocalPcmDiagnosisService
        class Recover(RecoveryApi):
            def __init__(self): super().__init__(); self.attempts = 0; self.online = False
            def recover_diagnosis(self, account, session, *args):
                self.attempts += 1
                if not self.online: raise OSError('offline')
                return {'sessionId': session}
        with tempfile.TemporaryDirectory() as directory:
            api = Recover()
            service = LocalPcmDiagnosisService(SECRET, api, FakeTurn, Planner, os.path.join(directory, 'outbox'), test_only=True, retry_interval=.02)
            await service.start()
            try:
                session, operation = str(uuid.uuid4()), str(uuid.uuid4())
                store = service.recovery
                store.remember(42, session, operation)
                store.stage_report(operation, 'finish', 'event', 0, {'directionId':'java','summary':'brief','findings':[],'presentationAdvice':None})
                store.defer_staged(operation)
                for _ in range(100):
                    if api.attempts: break
                    await asyncio.sleep(.01)
                self.assertGreater(api.attempts, 0)
                self.assertEqual(store.db.execute('SELECT count(*) FROM staged').fetchone()[0], 1)
                api.online = True
                for _ in range(100):
                    if not store.recoverable: break
                    await asyncio.sleep(.01)
                self.assertFalse(store.recoverable)
                store.remember(42, str(uuid.uuid4()), str(uuid.uuid4()))
            finally: await service.close()

    async def test_close_does_not_release_store_while_retry_worker_runs(self):
        import threading
        from pcm_recovery_service import LocalPcmDiagnosisService
        class Slow(RecoveryApi):
            def __init__(self): super().__init__(); self.entered = threading.Event(); self.release = threading.Event()
            def recover_diagnosis(self, *args): self.entered.set(); self.release.wait(3); raise OSError('offline')
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'outbox'); api = Slow()
            service = LocalPcmDiagnosisService(SECRET, api, FakeTurn, Planner, path, test_only=True, retry_interval=.02)
            await service.start()
            session, operation = str(uuid.uuid4()), str(uuid.uuid4())
            service.recovery.remember(42, session, operation)
            service.recovery.stage_report(operation, 'finish', 'event', 0, {'directionId':'java','summary':'brief','findings':[],'presentationAdvice':None})
            service.recovery.defer_staged(operation)
            try:
                self.assertTrue(await asyncio.to_thread(api.entered.wait, 1))
                await asyncio.wait_for(service.close(), .5)
                with self.assertRaises(BlockingIOError): DiagnosisRecovery(path)
            finally: api.release.set()
            for _ in range(100):
                await asyncio.sleep(.01)
                try: reopened = DiagnosisRecovery(path)
                except BlockingIOError: continue
                reopened.close(); break
            else: self.fail('store lock was not released after worker finished')
    def test_rejects_nonfinite_timeout_and_renewal_interval(self):
        from pcm_recovery_service import LocalPcmDiagnosisService
        for key in ('startup_timeout', 'renewal_interval'):
            for value in (float('nan'), float('inf'), float('-inf')):
                with self.subTest(key=key, value=value), self.assertRaises(ValueError):
                    LocalPcmDiagnosisService(SECRET, RecoveryApi(), lambda: None, lambda: None, ':memory:', test_only=True, **{key: value})

    async def test_local_service_renews_via_java_http_adapter_and_cancels_on_close(self):
        import json, threading
        from http.server import BaseHTTPRequestHandler, HTTPServer
        from java_api import JavaApi
        from pcm_recovery_service import LocalPcmDiagnosisService
        from test_transport import grant
        now = [100]
        renewed = threading.Event()
        calls = []
        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args): pass
            def respond(self, value):
                data = json.dumps(value).encode(); self.send_response(200); self.end_headers(); self.wfile.write(data)
            def do_GET(self):
                self.respond({'purpose': 'DIAGNOSIS', 'directionId': 'java', 'resume': 'synthetic', 'epoch': 0, 'route': [{'capabilityId': 'java:core'}]})
            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
                calls.append((self.path, self.headers.get('X-Realtime-Service'), self.headers.get('X-Realtime-Grant')))
                if self.path.endswith('/diagnosis-register'):
                    self.respond({'epoch': 0})
                elif self.path.endswith('/provider-start'):
                    self.respond({'started': True})
                elif self.path.endswith('/renew-grant'):
                    self.respond({'token': grant(account=body['accountId'], session=body['sessionId'], expires=200)})
                    renewed.set()
                elif self.path.endswith('/diagnosis-cancel-operation'):
                    self.respond({'cancelled': True, 'completed': False})
                else: self.send_error(404)
        server = HTTPServer(('127.0.0.1', 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True); thread.start()
        self.writers = []
        self.send = WebSocketTransportTest.send.__get__(self)
        self.receive = WebSocketTransportTest.receive.__get__(self)
        try:
            with tempfile.TemporaryDirectory() as directory:
                api = JavaApi(f'http://127.0.0.1:{server.server_port}', 'service-secret')
                service = LocalPcmDiagnosisService(SECRET, api, FakeTurn, Planner, os.path.join(directory, 'outbox'), test_only=True, clock=lambda: now[0], renewal_interval=.05)
                listener = await service.start(); self.port = listener.sockets[0].getsockname()[1]
                try:
                    reader, writer, _ = await WebSocketTransportTest.connect(self, grant(expires=101))
                    self.assertEqual((await self.receive(reader))['type'], 'opened')
                    self.assertTrue(await asyncio.to_thread(renewed.wait, 1))
                    await asyncio.sleep(.01); now[0] = 102
                    await self.send(writer, {'type': 'close'})
                    self.assertEqual((await self.receive(reader))['type'], 'closed')
                    self.assertTrue(any(path.endswith('/renew-grant') and credential == 'service-secret' and token for path, credential, token in calls))
                    self.assertTrue(any(path.endswith('/diagnosis-cancel-operation') for path, _, _ in calls))
                finally:
                    await service.close()
                    for writer in self.writers:
                        writer.close(); await writer.wait_closed()
        finally:
            server.shutdown(); server.server_close(); thread.join()
    async def test_inherited_operation_is_cancelled_before_listen_and_failure_is_closed(self):
        from pcm_recovery_service import LocalPcmDiagnosisService
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'outbox')
            op, session = str(uuid.uuid4()), str(uuid.uuid4())
            store = DiagnosisRecovery(path)
            store.remember(42, session, op)
            store.close()
            api = RecoveryApi()
            api.fail = True
            service = LocalPcmDiagnosisService(SECRET, api, FakeTurn, Planner, path, clock=lambda: 100, test_only=True)
            with self.assertRaises(RuntimeError):
                await service.start()
            self.assertIsNone(service.transport.server)
            api.fail = False
            await service.start()
            self.assertEqual(api.cancelled, [(42, session, op)] * 2)
            self.assertIsNotNone(service.transport.server)
            self.assertIs(service.transport.authority, service.authority)
            diagnosis = service.transport.diagnosis_factory()
            self.assertIs(diagnosis.authority, service.authority)
            self.assertIs(diagnosis.recovery, service.recovery)
            diagnosis.close()
            await service.close()

    async def test_timeout_never_listens_and_retains_lock_until_call_returns(self):
        import threading
        from pcm_recovery_service import LocalPcmDiagnosisService
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'outbox')
            store = DiagnosisRecovery(path)
            store.remember(42, str(uuid.uuid4()), str(uuid.uuid4()))
            store.close()
            entered, release = threading.Event(), threading.Event()
            class Slow(RecoveryApi):
                def cancel_diagnosis_operation(self, *args):
                    entered.set()
                    release.wait(2)
                    return {'cancelled': True}
            service = LocalPcmDiagnosisService(SECRET, Slow(), FakeTurn, Planner, path,
                                               clock=lambda: 100, test_only=True, startup_timeout=.05)
            with self.assertRaises(asyncio.TimeoutError):
                await service.start()
            self.assertTrue(entered.is_set())
            self.assertIsNone(service.transport.server)
            with self.assertRaises(BlockingIOError):
                DiagnosisRecovery(path)
            release.set()
            for _ in range(100):
                await asyncio.sleep(.01)
                try:
                    store = DiagnosisRecovery(path)
                except BlockingIOError:
                    continue
                store.close()
                break
            else:
                self.fail('recovery owner was not released')

    async def test_close_during_recovery_prevents_late_listener(self):
        import threading
        from pcm_recovery_service import LocalPcmDiagnosisService
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'outbox')
            store = DiagnosisRecovery(path)
            store.remember(42, str(uuid.uuid4()), str(uuid.uuid4()))
            store.close()
            entered, release = threading.Event(), threading.Event()
            class Slow(RecoveryApi):
                def cancel_diagnosis_operation(self, *args):
                    entered.set()
                    release.wait(2)
                    return {'cancelled': True}
            service = LocalPcmDiagnosisService(SECRET, Slow(), FakeTurn, Planner, path,
                                               clock=lambda: 100, test_only=True)
            task = asyncio.create_task(service.start())
            self.assertTrue(await asyncio.to_thread(entered.wait, 1))
            await asyncio.wait_for(service.close(), 1)
            release.set()
            await asyncio.gather(task, return_exceptions=True)
            await asyncio.sleep(.05)
            self.assertIsNone(service.transport.server)
            with self.assertRaises(RuntimeError):
                await service.start()

    async def test_close_during_bind_cancels_start(self):
        from pcm_recovery_service import LocalPcmDiagnosisService
        with tempfile.TemporaryDirectory() as directory:
            service = LocalPcmDiagnosisService(SECRET, RecoveryApi(), FakeTurn, Planner,
                                               os.path.join(directory, 'outbox'), test_only=True)
            entered = asyncio.Event()
            async def bind():
                entered.set()
                await asyncio.Event().wait()
            service.transport.start = bind
            task = asyncio.create_task(service.start())
            await asyncio.wait_for(entered.wait(), 1)
            await asyncio.wait_for(service.close(), 1)
            await asyncio.gather(task, return_exceptions=True)
            self.assertIsNone(service.transport.server)
            store = DiagnosisRecovery(service.path)
            store.close()

    async def test_failed_bind_keeps_store_owned_for_inflight_connection(self):
        import threading
        from pcm_recovery_service import LocalPcmDiagnosisService
        from test_websocket_transport import WebSocketTransportTest
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'outbox')
            entered, release = threading.Event(), threading.Event()
            class Slow(RecoveryApi):
                def register_diagnosis_operation(self, *args):
                    entered.set()
                    release.wait(3)
                    return super().register_diagnosis_operation(*args)
            service = LocalPcmDiagnosisService(SECRET, Slow(), FakeTurn, EvidencePlanner, path,
                                               clock=lambda: 100, test_only=True)
            original = service.transport.start
            self.writers = []
            self.send = WebSocketTransportTest.send.__get__(self)
            async def bind_then_fail():
                server = await original()
                self.port = server.sockets[0].getsockname()[1]
                await WebSocketTransportTest.connect(self)
                self.assertTrue(await asyncio.to_thread(entered.wait, 1))
                raise RuntimeError('startup failed after accept')
            service.transport.start = bind_then_fail
            try:
                with self.assertRaises(RuntimeError):
                    await service.start()
                with self.assertRaises(BlockingIOError):
                    DiagnosisRecovery(path)
            finally:
                release.set()
                for writer in self.writers:
                    writer.close()
                    await writer.wait_closed()
                for _ in range(100):
                    await asyncio.sleep(.01)
                    await service.close()
                    if service.recovery is None:
                        break
            self.assertIsNone(service.recovery)
            store = DiagnosisRecovery(path)
            store.close()

    async def test_requires_explicit_test_opt_in(self):
        from pcm_recovery_service import LocalPcmDiagnosisService
        with self.assertRaises(ValueError):
            LocalPcmDiagnosisService(SECRET, RecoveryApi(), FakeTurn, Planner, '/tmp/not-used')


class EvidencePlanner(Planner):
    def observe(self, evidence):
        self.evidence = evidence


class LifecycleTest(unittest.IsolatedAsyncioTestCase):
    connect = WebSocketTransportTest.connect
    send = WebSocketTransportTest.send
    receive = WebSocketTransportTest.receive

    async def test_normal_close_cancels_and_releases_outbox(self):
        from pcm_recovery_service import LocalPcmDiagnosisService
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'outbox')
            api = RecoveryApi()
            service = LocalPcmDiagnosisService(SECRET, api, FakeTurn, EvidencePlanner, path,
                                               clock=lambda: 100, test_only=True)
            server = await service.start()
            self.port, self.writers = server.sockets[0].getsockname()[1], []
            reader, writer, _ = await self.connect()
            self.assertEqual((await self.receive(reader))['type'], 'opened')
            await self.send(writer, {'type': 'close'})
            self.assertEqual((await self.receive(reader))['type'], 'closed')
            self.assertEqual(api.cancelled, [api.registered])
            await service.close()
            store = DiagnosisRecovery(path)
            self.assertTrue(store.retry_pending(api))
            self.assertEqual(api.cancelled, [api.registered])
            store.close()
            writer.close()
            await writer.wait_closed()

    async def test_child_exit_after_pcm_is_recovered_on_restart(self):
        import sqlite3
        import sys
        from contextlib import closing
        from pcm_recovery_service import LocalPcmDiagnosisService
        with tempfile.TemporaryDirectory() as directory:
            path = os.path.join(directory, 'outbox')
            script = """
import asyncio, base64, json, sys, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
sys.path.insert(0, 'tests')
from mimo_diagnosis_turn import MimoDiagnosisTurn
from mimo_http_transport import MimoHttpTransport
from pcm_recovery_service import LocalPcmDiagnosisService
from test_mimo_turn import output_wav
from test_pcm_recovery_service import RecoveryApi, EvidencePlanner, SECRET
class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args): pass
    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        if body['model'] == 'mimo-v2.6-pro':
            assert body['messages'][0]['content'][0]['type'] == 'input_audio'
            message = {'content': json.dumps({'question': 'Next question?', 'evidence': ['Synthetic observation']})}
        else:
            assert body['messages'][0]['content'] == 'Next question?'
            message = {'audio': {'data': base64.b64encode(output_wav()).decode()}}
        payload = json.dumps({'choices': [{'message': message}]}).encode()
        self.send_response(200)
        self.send_header('Content-Length', str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)
async def main():
    http = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
    threading.Thread(target=http.serve_forever, daemon=True).start()
    post = MimoHttpTransport('synthetic-key', 'http://127.0.0.1:%d/' % http.server_port,
                             allow_insecure_localhost=True)
    service = LocalPcmDiagnosisService(SECRET, RecoveryApi(), lambda: MimoDiagnosisTurn(post, test_only=True), EvidencePlanner,
                                       sys.argv[1], clock=lambda: 100, test_only=True)
    server = await service.start()
    print(server.sockets[0].getsockname()[1], flush=True)
    await asyncio.Event().wait()
asyncio.run(main())
"""
            child = await asyncio.create_subprocess_exec(sys.executable, '-c', script, path,
                                                          stdout=asyncio.subprocess.PIPE,
                                                          stderr=asyncio.subprocess.PIPE)
            self.writers = []
            try:
                line = await asyncio.wait_for(child.stdout.readline(), 3)
                self.assertTrue(line, (await child.stderr.read()).decode() if child.returncode is not None else 'no port')
                self.port = int(line)
                reader, writer, _ = await self.connect()
                self.assertEqual((await self.receive(reader))['type'], 'opened')
                await self.send(writer, {'type': 'pcm_start', 'encoding': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1})
                await self.send(writer, {'type': 'pcm_chunk', 'sequence': 0, 'data': 'AQI='})
                await self.send(writer, {'type': 'pcm_end'})
                self.assertEqual((await self.receive(reader))['type'], 'audio_chunk')
                self.assertEqual((await self.receive(reader))['type'], 'turn_complete')
            finally:
                if child.returncode is None:
                    child.kill()
                await child.wait()
                for writer in self.writers:
                    writer.close()
                    await writer.wait_closed()
            with closing(sqlite3.connect(path)) as db:
                rows = db.execute('SELECT account, session, operation FROM pending').fetchall()
            self.assertEqual(len(rows), 1)
            with open(path, 'rb') as file:
                data = file.read()
            for value in (b'private', b'Synthetic observation', b'Next question?', b'synthetic-key', b'AQI='):
                self.assertNotIn(value, data)
            api = RecoveryApi()
            restarted = LocalPcmDiagnosisService(SECRET, api, FakeTurn, Planner, path, clock=lambda: 100, test_only=True)
            await restarted.start()
            self.assertEqual(api.cancelled, rows)
            await restarted.close()
            store = DiagnosisRecovery(path)
            self.assertTrue(store.retry_pending(api))
            store.close()
