"""Bounded, opt-in HTTP transport for the experimental MiMo adapter.

No redirects, retries, logging, or persistence. A daemon worker bounds the
caller's wait even if name resolution stalls; such a worker may outlive the
call until the underlying system operation returns.
"""
import http.client
import ipaddress
import json
import math
import queue
import socket
import threading
import time
from urllib.parse import urlsplit


class MimoHttpTransport:
    DEFAULT_ENDPOINT = 'https://api.xiaomimimo.com/v1/chat/completions'
    # A timed-out DNS/connect worker can outlive its caller. Limit all transport
    # instances together, and retain the slot until that worker actually exits.
    _worker_slots = threading.BoundedSemaphore(4)

    def __init__(self, api_key, endpoint=DEFAULT_ENDPOINT, max_response_bytes=4 * 1024 * 1024, *, allow_insecure_localhost=False):
        if not isinstance(api_key, str) or not api_key or '\r' in api_key or '\n' in api_key:
            raise ValueError('invalid API key')
        parts = urlsplit(endpoint)
        if parts.username or parts.password or parts.fragment or not parts.hostname:
            raise ValueError('invalid endpoint')
        if parts.scheme == 'https' and (parts.hostname != 'api.xiaomimimo.com' or parts.port not in (None, 443) or parts.path != '/v1/chat/completions' or parts.query):
            raise ValueError('invalid provider endpoint')
        if parts.scheme != 'https':
            try:
                local = ipaddress.ip_address(parts.hostname).is_loopback
            except ValueError:
                local = False
            if parts.scheme != 'http' or not allow_insecure_localhost or not local:
                raise ValueError('HTTPS required')
        if isinstance(max_response_bytes, bool) or not isinstance(max_response_bytes, int) or not 0 < max_response_bytes <= 16 * 1024 * 1024:
            raise ValueError('invalid response limit')
        self._key, self._parts, self._limit = api_key, parts, max_response_bytes

    def __call__(self, body, timeout, cancelled):
        if isinstance(timeout, bool) or not isinstance(timeout, (int, float)) or not math.isfinite(timeout) or not 0 < timeout <= 60:
            raise ValueError('invalid timeout')
        if cancelled.is_set():
            raise InterruptedError('request cancelled')
        payload = json.dumps(body, ensure_ascii=False, separators=(',', ':')).encode('utf-8')
        slots = self._worker_slots
        if not slots.acquire(blocking=False):
            raise ValueError('provider busy')
        result = queue.Queue(maxsize=1)
        deadline = time.monotonic() + timeout
        connection = [None]
        active_socket = [None]
        def run():
            conn = None
            try:
                cls = http.client.HTTPSConnection if self._parts.scheme == 'https' else http.client.HTTPConnection
                conn = cls(self._parts.hostname, self._parts.port, timeout=timeout)
                connection[0] = conn
                if cancelled.is_set(): raise InterruptedError('request cancelled')
                if time.monotonic() >= deadline: raise TimeoutError('request timed out')
                conn.connect()
                active_socket[0] = conn.sock
                if cancelled.is_set(): raise InterruptedError('request cancelled')
                if time.monotonic() >= deadline: raise TimeoutError('request timed out')
                path = self._parts.path or '/'
                if self._parts.query: path += '?' + self._parts.query
                conn.request('POST', path, payload, {'Content-Type': 'application/json', 'api-key': self._key, 'Connection': 'close'})
                response = conn.getresponse()
                if response.status != 200:
                    raise ValueError('provider HTTP error')
                length = response.getheader('Content-Length')
                if length is not None and (not length.isdecimal() or int(length) > self._limit):
                    raise ValueError('response too large or invalid')
                chunks, size = [], 0
                while True:
                    if cancelled.is_set(): raise InterruptedError('request cancelled')
                    remaining = deadline - time.monotonic()
                    if remaining <= 0: raise TimeoutError('request timed out')
                    if active_socket[0]: active_socket[0].settimeout(remaining)
                    chunk = response.read(min(8192, self._limit + 1 - size))
                    if not chunk: break
                    size += len(chunk)
                    if size > self._limit: raise ValueError('response too large')
                    chunks.append(chunk)
                    if response.isclosed(): break
                parsed = json.loads(b''.join(chunks))
                if not isinstance(parsed, dict): raise ValueError('invalid response')
                result.put((True, parsed))
            except (socket.timeout, TimeoutError):
                result.put((False, TimeoutError('request timed out')))
            except Exception:
                result.put((False, ValueError('provider request failed')))
            finally:
                try:
                    if conn: conn.close()
                finally:
                    slots.release()
        try:
            threading.Thread(target=run, daemon=True).start()
        except BaseException:
            slots.release()
            raise
        while True:
            remaining = deadline - time.monotonic()
            if cancelled.is_set() or remaining <= 0:
                sock = active_socket[0]
                if sock:
                    try: sock.shutdown(socket.SHUT_RDWR)
                    except OSError: pass
                if cancelled.is_set(): raise InterruptedError('request cancelled')
                raise TimeoutError('request timed out')
            try:
                ok, value = result.get(timeout=min(.05, remaining))
                if cancelled.is_set(): raise InterruptedError('request cancelled')
                if ok: return value
                raise value
            except queue.Empty:
                pass
