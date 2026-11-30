"""Synthetic RGB frame experiment; connected only to the loopback fake transport.

This fake does not inspect pixels. Its fixed advice is an interface placeholder,
not an assessment of a person. The caller owns and must discard input buffers.
Real devices, denied permissions and network loss have not been validated.
"""
import threading
import time

from authorization import GrantAuthority


class VideoFakeSession:
    MAX_DIMENSION = 100
    MAX_FRAMES = 10
    INTERVAL = 2

    def __init__(self, authority, clock=time.time):
        if not isinstance(authority, GrantAuthority):
            raise ValueError('shared grant authority required')
        self.authority, self.clock = authority, clock
        self.lock = threading.Lock()
        self.state = 'new'

    def begin(self, account, session, grant, mode):
        with self.lock:
            if self.state != 'new' or mode not in ('PHONE', 'VIDEO'):
                raise ValueError('invalid session')
            ticket = self.authority.issue(account, session, grant)
            self.deadline = self.authority.consume(ticket, account, session, grant)
            self.mode, self.count, self.last_frame = mode, 0, None
            self.state = 'active'
            return {'audio': False, 'video': mode == 'VIDEO'}

    def frame(self, pixels, width, height):
        with self.lock:
            if self.state != 'active':
                raise ValueError('session is closed')
            now = self.clock()
            if now >= self.deadline or self.count >= self.MAX_FRAMES:
                self._close()
                raise ValueError('session expired or frame limit reached')
            if self.mode != 'VIDEO':
                raise ValueError('video disabled')
            if (type(width) is not int or type(height) is not int
                    or not 1 <= width <= self.MAX_DIMENSION or not 1 <= height <= self.MAX_DIMENSION
                    or not isinstance(pixels, (bytes, bytearray)) or len(pixels) != width * height * 3):
                raise ValueError('invalid RGB frame')
            if self.last_frame is not None and now - self.last_frame < self.INTERVAL:
                raise ValueError('frame rate exceeded')
            self.count += 1
            self.last_frame = now
            return {'presentationAdvice': 'Consider even lighting and a clear camera angle.'}

    def _close(self):
        for name in ('deadline', 'mode', 'count', 'last_frame'):
            if hasattr(self, name):
                delattr(self, name)
        self.state = 'closed'

    def close(self):
        with self.lock:
            self._close()

    cancel = close
