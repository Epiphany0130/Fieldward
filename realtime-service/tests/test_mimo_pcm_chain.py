"""Synthetic local PCM chain with a loopback HTTP provider."""
import asyncio
import base64
import json
import os
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from mimo_diagnosis_planner import MimoDiagnosisPlanner
from mimo_diagnosis_turn import MimoDiagnosisTurn
from mimo_http_transport import MimoHttpTransport
from pcm_recovery_service import LocalPcmDiagnosisService
from test_mimo_turn import output_wav
from test_pcm_recovery_service import RecoveryApi
from test_transport import SECRET
from test_websocket_transport import WebSocketTransportTest

class Handler(BaseHTTPRequestHandler):
    requests = []
    def log_message(self, *args): pass
    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        self.requests.append(body)
        if body['model'] == 'mimo-v2.5-tts':
            message = {'audio': {'data': base64.b64encode(output_wav()).decode()}}
        elif isinstance(body['messages'][0]['content'], list):
            message = {'content': json.dumps({'question': 'Next?', 'evidence': ['Synthetic observation']})}
        elif 'route' in json.loads(body['messages'][-1]['content']):
            message = {'content': json.dumps({'modules': ['java:core'], 'question': 'Question?'})}
        else:
            message = {'content': json.dumps({'summary': 'Synthetic', 'findings': [{'capabilityId': 'java:core', 'outcome': 'PASSED', 'highlight': 'Synthetic observation', 'evidence': [0]}]})}
        payload = json.dumps({'choices': [{'message': message}]}).encode()
        self.send_response(200)
        self.send_header('Content-Length', str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

class ChainTest(unittest.IsolatedAsyncioTestCase):
    connect = WebSocketTransportTest.connect
    send = WebSocketTransportTest.send
    receive = WebSocketTransportTest.receive
    async def test_opt_in_metering_covers_planning_audio_and_reporting(self):
        class UsageHandler(Handler):
            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
                if body['model'] == 'mimo-v2.5-tts':
                    message = {'audio': {'data': base64.b64encode(output_wav()).decode()}}
                elif isinstance(body['messages'][0]['content'], list):
                    message = {'content': json.dumps({'question': 'Next?', 'evidence': ['Synthetic']})}
                elif 'route' in json.loads(body['messages'][-1]['content']):
                    message = {'content': json.dumps({'modules': ['java:core'], 'question': 'Question?'})}
                else:
                    message = {'content': json.dumps({'summary': 'Synthetic', 'findings': [{'capabilityId': 'java:core', 'outcome': 'PASSED', 'highlight': 'Synthetic', 'evidence': [0]}]})}
                payload = json.dumps({'usage': {'prompt_tokens': 2, 'completion_tokens': 1, 'total_tokens': 3}, 'choices': [{'message': message}]}).encode()
                self.send_response(200); self.send_header('Content-Length', str(len(payload))); self.end_headers(); self.wfile.write(payload)
        http = ThreadingHTTPServer(('127.0.0.1', 0), UsageHandler)
        thread = threading.Thread(target=http.serve_forever, daemon=True); thread.start()
        with tempfile.TemporaryDirectory() as directory:
            post = MimoHttpTransport('synthetic-key', f'http://127.0.0.1:{http.server_port}/', allow_insecure_localhost=True)
            api = RecoveryApi()
            service = LocalPcmDiagnosisService(SECRET, api, lambda: None, lambda: None,
                os.path.join(directory, 'outbox'), clock=lambda: 100, test_only=True, metered_post=post)
            self.writers = []
            try:
                server = await service.start(); self.port = server.sockets[0].getsockname()[1]
                reader, writer, _ = await self.connect()
                self.assertEqual((await self.receive(reader))['type'], 'opened')
                await self.send(writer, {'type': 'pcm_start', 'encoding': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1})
                await self.send(writer, {'type': 'pcm_chunk', 'sequence': 0, 'data': 'AQI='})
                await self.send(writer, {'type': 'pcm_end'})
                self.assertEqual((await self.receive(reader))['type'], 'audio_chunk')
                self.assertEqual((await self.receive(reader))['type'], 'turn_complete')
                await self.send(writer, {'type': 'complete', 'finish_request': 'finish', 'report_event': 'report'})
                self.assertEqual((await self.receive(reader))['type'], 'completed')
                records = service.recovery.export_provider_usage()
                self.assertEqual(len(records), 4)
                self.assertGreaterEqual(len(api.provider_starts), 4)
                self.assertTrue(all(item['status'] == 'KNOWN' and item['total_tokens'] == 3 for item in records))
            finally:
                await service.close()
                for writer in self.writers: writer.close(); await writer.wait_closed()
                await asyncio.to_thread(http.shutdown); http.server_close(); thread.join()
    async def test_empty_evidence_two_turns_pass_question_and_complete_pending(self):
        class EmptyHandler(Handler):
            requests = []
            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
                self.requests.append(body)
                if body['model'] == 'mimo-v2.5-tts':
                    message = {'audio': {'data': base64.b64encode(output_wav()).decode()}}
                elif isinstance(body['messages'][0]['content'], list):
                    message = {'content': json.dumps({'question': 'Next?', 'evidence': []})}
                else:
                    message = {'content': json.dumps({'modules': ['java:core'], 'question': 'Question?'})}
                payload = json.dumps({'choices': [{'message': message}]}).encode()
                self.send_response(200)
                self.send_header('Content-Length', str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)
        http = ThreadingHTTPServer(('127.0.0.1', 0), EmptyHandler)
        thread = threading.Thread(target=http.serve_forever, daemon=True); thread.start()
        with tempfile.TemporaryDirectory() as directory:
            api = RecoveryApi()
            post = MimoHttpTransport('synthetic-key', f'http://127.0.0.1:{http.server_port}/', allow_insecure_localhost=True)
            service = LocalPcmDiagnosisService(SECRET, api, lambda: MimoDiagnosisTurn(post, test_only=True),
                lambda: MimoDiagnosisPlanner(post, test_only=True), os.path.join(directory, 'outbox'),
                clock=lambda: 100, test_only=True)
            self.writers = []
            try:
                server = await service.start(); self.port = server.sockets[0].getsockname()[1]
                reader, writer, _ = await self.connect()
                self.assertEqual((await self.receive(reader))['type'], 'opened')
                for _ in range(2):
                    await self.send(writer, {'type': 'pcm_start', 'encoding': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1})
                    await self.send(writer, {'type': 'pcm_chunk', 'sequence': 0, 'data': 'AQI='})
                    await self.send(writer, {'type': 'pcm_end'})
                    self.assertEqual((await self.receive(reader))['type'], 'audio_chunk')
                    self.assertEqual((await self.receive(reader))['type'], 'turn_complete')
                turns = [request for request in EmptyHandler.requests if isinstance(request['messages'][0]['content'], list)]
                self.assertEqual(len(turns), 2)
                self.assertIn('Question?', str(turns[0]['messages'][0]['content']))
                self.assertIn('Next?', str(turns[1]['messages'][0]['content']))
                await self.send(writer, {'type': 'complete', 'finish_request': 'finish', 'report_event': 'report'})
                self.assertEqual((await self.receive(reader))['type'], 'completed')
                report = next(call[2] for call in api.calls if isinstance(call, tuple) and call[0] == 'report')
                self.assertEqual(report['findings'], [{'capabilityId': 'java:core', 'outcome': 'PENDING', 'highlight': '证据不足，待核验'}])
                self.assertEqual(len(EmptyHandler.requests), 5)  # plan + two understanding/TTS pairs
            finally:
                await service.close()
                for writer in self.writers:
                    writer.close(); await writer.wait_closed()
                await asyncio.to_thread(http.shutdown); http.server_close(); thread.join()

    async def test_synthetic_chain_cleans_temporary_state(self):
        Handler.requests = []
        http = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        thread = threading.Thread(target=http.serve_forever, daemon=True); thread.start()
        with tempfile.TemporaryDirectory() as directory:
            api = RecoveryApi()
            post = MimoHttpTransport('synthetic-key', f'http://127.0.0.1:{http.server_port}/', allow_insecure_localhost=True)
            planners = []
            def factory():
                planner = MimoDiagnosisPlanner(post, test_only=True); planners.append(planner); return planner
            service = LocalPcmDiagnosisService(SECRET, api, lambda: MimoDiagnosisTurn(post, test_only=True), factory,
                                               os.path.join(directory, 'outbox'), clock=lambda: 100, test_only=True)
            self.writers = []
            try:
                server = await service.start(); self.port = server.sockets[0].getsockname()[1]
                reader, writer, _ = await self.connect()
                self.assertEqual((await self.receive(reader))['type'], 'opened')
                await self.send(writer, {'type': 'pcm_start', 'encoding': 'pcm_s16le', 'sample_rate': 16000, 'channels': 1})
                await self.send(writer, {'type': 'pcm_chunk', 'sequence': 0, 'data': 'AQI='})
                await self.send(writer, {'type': 'pcm_end'})
                self.assertEqual((await self.receive(reader))['type'], 'audio_chunk')
                self.assertEqual((await self.receive(reader))['type'], 'turn_complete')
                await self.send(writer, {'type': 'complete', 'finish_request': 'finish', 'report_event': 'report'})
                self.assertEqual((await self.receive(reader))['type'], 'completed')
                report = next(call[2] for call in api.calls if isinstance(call, tuple) and call[0] == 'report')
                self.assertEqual(report['findings'][0]['outcome'], 'PENDING')
                self.assertEqual(planners[0].state, 'closed')
                self.assertEqual(planners[0].points, [])
                self.assertFalse(hasattr(planners[0], 'report'))
                self.assertEqual(len(Handler.requests), 4)
                self.assertIn('Synthetic observation', str(Handler.requests[-1]))
                self.assertNotIn('AQI=', str(Handler.requests[-1]))
                with open(os.path.join(directory, 'outbox'), 'rb') as file: stored = file.read()
                for value in (b'private', b'Synthetic observation', b'synthetic-key', b'AQI='):
                    self.assertNotIn(value, stored)
            finally:
                await service.close()
                for writer in self.writers:
                    writer.close(); await writer.wait_closed()
                await asyncio.to_thread(http.shutdown); http.server_close(); thread.join()
