import io
import json
import socket
import unittest
from urllib.error import HTTPError

from java_api import JavaApi


class Response:
    def __init__(self, value):
        self.value = json.dumps(value).encode()
    def __enter__(self): return self
    def __exit__(self, *args): pass
    def read(self, size): return self.value


class FakeJava:
    def __init__(self):
        self.requests = []
        self.fail = None
    def __call__(self, request, timeout):
        self.requests.append((request, timeout))
        if self.fail:
            error, self.fail = self.fail, None
            raise error
        if request.full_url.endswith('/completion-grant'):
            return Response({'token': 'fresh'})
        return Response({'ok': True})


class JavaApiTest(unittest.TestCase):
    def test_consume_grant_preserves_bound_identity(self):
        session = '00000000-0000-0000-0000-000000000001'
        self.api.consume_grant(3, session, 'grant')
        request = self.fake.requests[0][0]
        self.assertTrue(request.full_url.endswith('/consume-grant'))
        self.assertEqual(request.get_header('X-realtime-grant'), 'grant')
        self.assertEqual(json.loads(request.data), {'accountId':3, 'sessionId':session})
    def test_recover_diagnosis_uses_operation_not_expired_grant(self):
        session = '00000000-0000-0000-0000-000000000001'
        operation = '00000000-0000-0000-0000-000000000002'
        report = {'directionId': 'java', 'summary': '', 'findings': [], 'presentationAdvice': None}
        self.api.recover_diagnosis(3, session, operation, 'finish', 'event', report, 1)
        request = self.fake.requests[0][0]
        self.assertTrue(request.full_url.endswith('/diagnosis-recover-complete'))
        self.assertIsNone(request.get_header('X-realtime-grant'))
        self.assertEqual(json.loads(request.data)['operationId'], operation)
    def test_atomic_diagnosis_completion_preserves_request_and_report(self):
        session = '00000000-0000-0000-0000-000000000001'
        report = {'directionId': 'java', 'summary': 'summary', 'findings': []}
        self.api.complete_diagnosis(3, session, 'grant', 'finish', 'event', report, 9)
        request = self.fake.requests[0][0]
        self.assertTrue(request.full_url.endswith('/diagnosis-complete'))
        self.assertEqual(request.get_header('X-realtime-grant'), 'grant')
        self.assertEqual(json.loads(request.data), {'accountId': 3, 'sessionId': session,
                         'requestId': 'finish', 'eventId': 'event', 'report': report, 'epoch': 9})
    def test_timeout_must_be_positive_and_finite(self):
        for value in (float('nan'), float('inf'), float('-inf'), 0, -1):
            with self.subTest(timeout=value), self.assertRaises(ValueError):
                JavaApi('http://127.0.0.1:9999', 'secret', timeout=value)

    def setUp(self):
        self.fake = FakeJava()
        self.api = JavaApi('http://127.0.0.1:9999', 'service-secret', opener=self.fake)
    def test_heartbeat_sends_only_session_identity_and_grant(self):
        session = '00000000-0000-0000-0000-000000000001'
        self.api.heartbeat(3, session, 'session-grant')
        request = self.fake.requests[0][0]
        self.assertTrue(request.full_url.endswith('/heartbeat'))
        self.assertEqual(request.get_header('X-realtime-service'), 'service-secret')
        self.assertEqual(request.get_header('X-realtime-grant'), 'session-grant')
        self.assertEqual(json.loads(request.data), {'accountId': 3, 'sessionId': session})
    def test_provider_start_sends_bound_identity_and_grant(self):
        session = '00000000-0000-0000-0000-000000000001'
        self.api.provider_start(3, session, 'grant')
        request = self.fake.requests[0][0]
        self.assertTrue(request.full_url.endswith('/provider-start'))
        self.assertEqual(request.get_header('X-realtime-service'), 'service-secret')
        self.assertEqual(request.get_header('X-realtime-grant'), 'grant')
        self.assertEqual(json.loads(request.data), {'accountId': 3, 'sessionId': session})
    def test_renew_grant_preserves_account_session_and_prior_grant(self):
        session = '00000000-0000-0000-0000-000000000001'
        self.fake = FakeJava()
        original = self.fake
        def respond(request, timeout):
            original.requests.append((request, timeout))
            return Response({'token': 'fresh'})
        self.api = JavaApi('http://127.0.0.1:9999', 'service-secret', opener=respond)
        self.assertEqual(self.api.renew_grant(3, session, 'old'), 'fresh')
        request = original.requests[0][0]
        self.assertTrue(request.full_url.endswith('/renew-grant'))
        self.assertEqual(request.get_header('X-realtime-grant'), 'old')
        self.assertEqual(json.loads(request.data), {'accountId': 3, 'sessionId': session})
    def test_context_and_report_contract(self):
        self.api.context(3, '00000000-0000-0000-0000-000000000001', 'session-grant')
        self.api.report(3, '00000000-0000-0000-0000-000000000001', 'completion-grant', 'event', {'summary': 'final'}, 9)
        first, second = [item[0] for item in self.fake.requests]
        self.assertTrue(first.full_url.endswith('/00000000-0000-0000-0000-000000000001/context?accountId=3'))
        self.assertEqual(first.get_header('X-realtime-service'), 'service-secret')
        self.assertEqual(first.get_header('X-realtime-grant'), 'session-grant')
        self.assertEqual(second.get_header('X-realtime-grant'), 'completion-grant')
        self.assertEqual(json.loads(second.data)['eventId'], 'event')
        self.assertEqual(json.loads(second.data)['epoch'], 9)
    def test_finish_and_cancel_send_epoch_and_bound_grant(self):
        session = '00000000-0000-0000-0000-000000000001'
        self.api.finish_diagnosis(3, session, 'grant', 'finish', 9)
        self.api.cancel_diagnosis(3, session, 9)
        first, second = [item[0] for item in self.fake.requests]
        self.assertTrue(first.full_url.endswith('/diagnosis-finish'))
        self.assertTrue(second.full_url.endswith('/diagnosis-cancel'))
        self.assertEqual(json.loads(first.data)['epoch'], 9)
        self.assertEqual(json.loads(second.data)['epoch'], 9)
        self.assertIsNone(second.get_header('X-realtime-grant'))
    def test_operation_registration_and_cancellation_contract(self):
        session, operation = '00000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000002'
        self.api.register_diagnosis_operation(3, session, 'grant', operation)
        self.api.cancel_diagnosis_operation(3, session, operation)
        first, second = [item[0] for item in self.fake.requests]
        self.assertTrue(first.full_url.endswith('/diagnosis-register'))
        self.assertTrue(second.full_url.endswith('/diagnosis-cancel-operation'))
        self.assertEqual(first.get_header('X-realtime-grant'), 'grant')
        self.assertIsNone(second.get_header('X-realtime-grant'))
        self.assertEqual(json.loads(first.data), json.loads(second.data))
        self.assertEqual(json.loads(second.data)['operationId'], operation)

    def test_disabled_error_is_propagated_without_retry(self):
        self.fake.fail = HTTPError('http://127.0.0.1', 503, 'disabled', {}, io.BytesIO())
        with self.assertRaises(HTTPError) as error: self.api.completion_grant(3, 's')
        error.exception.close()
        self.assertEqual(len(self.fake.requests), 1)
    def test_timeout_is_propagated_for_caller_to_retry(self):
        self.fake.fail = socket.timeout('timeout')
        with self.assertRaises(TimeoutError): self.api.completion_grant(3, 's')
        self.assertEqual(self.api.completion_grant(3, 's'), 'fresh')
        self.assertEqual(len(self.fake.requests), 2)
    def test_rejects_non_loopback(self):
        with self.assertRaises(ValueError): JavaApi('http://example.com', 'secret', opener=self.fake)

class FakeJavaServerTest(unittest.TestCase):
    def test_real_http_auth_and_disabled(self):
        from http.server import BaseHTTPRequestHandler, HTTPServer
        from threading import Thread
        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args): pass
            def do_GET(self):
                self.send_response(503 if self.headers.get('X-Realtime-Service') == 'secret'
                                   and self.headers.get('X-Realtime-Grant') == 'grant' else 401)
                self.end_headers()
        server = HTTPServer(('127.0.0.1', 0), Handler)
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            api = JavaApi(f'http://127.0.0.1:{server.server_port}', 'secret')
            with self.assertRaises(HTTPError) as error:
                api.context(3, '00000000-0000-0000-0000-000000000001', 'grant')
            self.assertEqual(error.exception.code, 503)
            error.exception.close()
            with self.assertRaises(HTTPError) as error:
                api.context(3, '00000000-0000-0000-0000-000000000001', 'wrong')
            self.assertEqual(error.exception.code, 401)
            error.exception.close()
        finally:
            server.shutdown()
            server.server_close()
            thread.join()
