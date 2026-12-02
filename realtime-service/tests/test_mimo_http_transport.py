import json
import http.client
import threading
import time
import unittest
from unittest.mock import patch
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from mimo_http_transport import MimoHttpTransport


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args): pass
    def do_POST(self):
        length = int(self.headers['Content-Length'])
        self.server.received = (self.path, self.headers.get('api-key'), json.loads(self.rfile.read(length)))
        if self.path == '/chunked':
            self.send_response(200)
            self.send_header('Transfer-Encoding', 'chunked')
            self.send_header('Connection', 'close')
            self.end_headers()
            try:
                self.wfile.write(b'40\r\n' + b'x' * 64 + b'\r\n0\r\n\r\n')
            except (BrokenPipeError, ConnectionResetError): pass
            return
        if self.path == '/stall-body':
            self.send_response(200)
            self.send_header('Content-Length', '100')
            self.send_header('Connection', 'close')
            self.end_headers()
            self.wfile.write(b'x')
            self.wfile.flush()
            time.sleep(1)
            return
        if self.path == '/slow':
            time.sleep(1)
        body = self.server.body
        try:
            self.send_response(self.server.status)
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError): pass


class TransportTest(unittest.TestCase):
    def setUp(self):
        self.server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        self.server.body = b'{"usage":{"total_tokens":5},"choices":[]}'
        self.server.status = 200
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.url = 'http://127.0.0.1:%s' % self.server.server_port
    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()
    def transport(self, path='/v1/chat/completions', **kwargs):
        return MimoHttpTransport('secret', endpoint=self.url + path, allow_insecure_localhost=True, **kwargs)
    def test_request_and_usage(self):
        transport = self.transport()
        result = transport({'model': 'test'}, 2, threading.Event())
        self.assertEqual(result['usage']['total_tokens'], 5)
        self.assertEqual(self.server.received, ('/v1/chat/completions', 'secret', {'model': 'test'}))
    def test_size_status_and_json(self):
        transport = self.transport(max_response_bytes=50)
        for body, status in ((b'x'*51, 200), (b'bad', 200), (b'private error', 400)):
            self.server.body, self.server.status = body, status
            with self.assertRaises(ValueError) as error: transport({}, 2, threading.Event())
            self.assertNotIn('private error', str(error.exception))
    def test_chunked_limit_and_redirect(self):
        with self.assertRaises(ValueError): self.transport('/chunked', max_response_bytes=50)({}, 2, threading.Event())
        self.server.status = 302
        with self.assertRaises(ValueError): self.transport()({}, 2, threading.Event())

    def test_cancel_stalled_close_response(self):
        cancelled = threading.Event()
        read_started = threading.Event()
        cancelled_at = []

        def cancel_during_read():
            if read_started.wait(2):
                cancelled_at.append(time.monotonic())
                cancelled.set()
        canceller = threading.Thread(target=cancel_during_read, daemon=True)
        canceller.start()
        read_finished = threading.Event()
        original_read = http.client.HTTPResponse.read
        real_thread = threading.Thread
        workers = []
        def capture_thread(*args, **kwargs):
            worker = real_thread(*args, **kwargs)
            if getattr(kwargs.get('target'), '__qualname__', '').startswith('MimoHttpTransport.__call__'):
                workers.append(worker)
            return worker
        def tracked_read(response, *args, **kwargs):
            read_started.set()
            try:
                return original_read(response, *args, **kwargs)
            finally:
                read_finished.set()
        with patch.object(http.client.HTTPResponse, 'read', tracked_read), patch('mimo_http_transport.threading.Thread', side_effect=capture_thread):
            with self.assertRaises(InterruptedError): self.transport('/stall-body')({}, 2, cancelled)
            canceller.join(.5)
            self.assertLess(time.monotonic() - cancelled_at[0], .7)
            self.assertTrue(read_finished.wait(.5), 'response read did not unblock')
            self.assertEqual(len(workers), 1)
            workers[0].join(.5)
            self.assertFalse(workers[0].is_alive(), 'transport worker did not exit')

    def test_timeout_and_cancel(self):
        transport = self.transport('/slow')
        start = time.monotonic()
        with self.assertRaises(TimeoutError): transport({}, .1, threading.Event())
        self.assertLess(time.monotonic()-start, .7)
        cancelled = threading.Event()
        threading.Timer(.1, cancelled.set).start()
        start = time.monotonic()
        with self.assertRaises(InterruptedError): transport({}, 2, cancelled)
        self.assertLess(time.monotonic()-start, .7)
    def test_cancel_during_connect_never_sends(self):
        entered, release, sent = threading.Event(), threading.Event(), threading.Event()
        class DelayedConnection:
            sock = None
            def __init__(self, *args, **kwargs): pass
            def connect(self):
                entered.set()
                release.wait(2)
            def request(self, *args, **kwargs): sent.set()
            def close(self): pass
        cancelled = threading.Event()
        errors = []
        transport = self.transport()
        def invoke():
            try: transport({'media': 'sensitive'}, 2, cancelled)
            except Exception as exc: errors.append(exc)
        with patch('mimo_http_transport.http.client.HTTPConnection', DelayedConnection):
            worker = threading.Thread(target=invoke)
            worker.start()
            self.assertTrue(entered.wait(1))
            cancelled.set()
            worker.join(1)
            release.set()
            self.assertFalse(worker.is_alive())
            self.assertIsInstance(errors[0], InterruptedError)
            self.assertFalse(sent.wait(.2))

    def test_rejects_nonofficial_https_endpoint(self):
        with self.assertRaises(ValueError): MimoHttpTransport('secret', endpoint='https://example.com/v1/chat/completions')

    def test_rejects_insecure_remote(self):
        with self.assertRaises(ValueError): MimoHttpTransport('secret', endpoint='http://example.com')

class WorkerCapacityTest(unittest.TestCase):
    def test_stalled_cancelled_worker_keeps_global_capacity_until_it_exits(self):
        entered, release, closed = threading.Event(), threading.Event(), threading.Event()
        class DelayedConnection:
            sock = None
            def __init__(self, *args, **kwargs): pass
            def connect(self):
                entered.set()
                release.wait(2)
            def close(self): closed.set()
        cancelled = threading.Event()
        failures = []
        first = MimoHttpTransport('secret')
        second = MimoHttpTransport('secret')
        def invoke():
            try: first({'media': 'sensitive'}, 2, cancelled)
            except Exception as exc: failures.append(exc)
        with patch.object(MimoHttpTransport, '_worker_slots', threading.BoundedSemaphore(1), create=True), \
             patch('mimo_http_transport.http.client.HTTPSConnection', DelayedConnection):
            worker = threading.Thread(target=invoke)
            worker.start()
            try:
                self.assertTrue(entered.wait(1))
                cancelled.set()
                worker.join(1)
                self.assertFalse(worker.is_alive())
                self.assertIsInstance(failures[0], InterruptedError)
                with self.assertRaisesRegex(ValueError, 'busy'):
                    second({}, .2, threading.Event())
            finally:
                release.set()
                self.assertTrue(closed.wait(1))
            deadline = time.monotonic() + 1
            while not MimoHttpTransport._worker_slots.acquire(blocking=False):
                self.assertLess(time.monotonic(), deadline, 'worker slot was not released')
                time.sleep(.01)
            MimoHttpTransport._worker_slots.release()

    def test_thread_start_failure_releases_capacity(self):
        slots = threading.BoundedSemaphore(1)
        with patch.object(MimoHttpTransport, '_worker_slots', slots), \
             patch('mimo_http_transport.threading.Thread.start', side_effect=RuntimeError('cannot start')):
            with self.assertRaises(RuntimeError):
                MimoHttpTransport('secret')({}, 1, threading.Event())
        self.assertTrue(slots.acquire(blocking=False))
        slots.release()


if __name__ == '__main__': unittest.main()
