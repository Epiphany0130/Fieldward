"""In-process, local-test-only diagnosis lifecycle; never deploy this service.

Replay protection is shared only by instances in this process, not transports or
other processes. Pending reports are memory-only and expire after five minutes.
"""
import base64
import copy
import functools
import hashlib
import threading
import time
import uuid

from authorization import verify_grant
from diagnosis_bridge import DiagnosisBridge

_replay_lock = threading.Lock()
_used_grants = {}


def _locked(method):
    @functools.wraps(method)
    def wrapped(self, *args, **kwargs):
        with self.lock:
            return method(self, *args, **kwargs)
    return wrapped


class DiagnosisSession:
    def __init__(self, secret, api, media_provider, diagnosis_provider, finish_session, clock=time.time):
        if not isinstance(secret, bytes) or len(secret) < 32:
            raise ValueError('invalid secret')
        self.secret, self.api, self.media_provider = secret, api, media_provider
        self.bridge = DiagnosisBridge(api, diagnosis_provider)
        self.finish_session, self.clock = finish_session, clock
        self.state = 'new'
        self.lock = threading.RLock()
        self.timer = None
        self.generation = 0

    def _arm(self, deadline):
        if self.timer:
            self.timer.cancel()
        self.generation += 1
        generation = self.generation
        self.deadline = deadline
        def expire():
            with self.lock:
                if self.generation == generation:
                    self.close()
        self.timer = threading.Timer(max(0, deadline - self.clock()), expire)
        self.timer.daemon = True
        self.timer.start()

    def _check_deadline(self):
        if self.clock() >= self.deadline:
            self.close()
            raise ValueError('session expired')

    @_locked
    def begin(self, account, session, grant, mode):
        if self.state != 'new' or type(account) is not int or account <= 0:
            raise ValueError('invalid session')
        try:
            session = str(uuid.UUID(session))
        except (ValueError, TypeError, AttributeError):
            raise ValueError('invalid session') from None
        now = self.clock()
        if not verify_grant(self.secret, grant, account, session, now=now):
            raise ValueError('invalid grant')
        body = base64.urlsafe_b64decode(grant.split('.')[0] + '===')
        expires = int(body.decode('ascii').split(':')[2])
        if expires - now > 300:
            raise ValueError('invalid grant lifetime')
        digest = hashlib.sha256(body).digest()
        with _replay_lock:
            for key, deadline in list(_used_grants.items()):
                if deadline <= now:
                    del _used_grants[key]
            if digest in _used_grants:
                raise ValueError('grant already used')
            _used_grants[digest] = expires
        plan = self.bridge.begin(account, session, grant)
        if self.clock() >= expires:
            raise ValueError('session expired')
        try:
            capabilities = self.media_provider.open(session, mode)
        except Exception:
            self.media_provider.close(session)
            raise
        self.account, self.session, self.plan = account, session, plan
        self.grant_deadline = expires
        self.state = 'active'
        self._arm(min(expires, now + 30))
        return {'plan': copy.deepcopy(plan), 'capabilities': capabilities}

    @_locked
    def media(self, data):
        if self.state != 'active':
            raise ValueError('session is not active')
        self._check_deadline()
        try:
            self.media_provider.cache(self.session, data, None)
        except Exception:
            self.close()
            raise
        self._arm(min(self.grant_deadline, self.clock() + 30))

    @_locked
    def complete(self, finish_request, report_event):
        if not all(isinstance(value, str) and value.strip() and len(value) <= 150
                   for value in (finish_request, report_event)):
            raise ValueError('invalid request')
        if self.state not in ('active', 'pending_finish', 'pending_report'):
            raise ValueError('invalid completion')
        self._check_deadline()
        if self.state == 'active':
            try:
                result = self.bridge.provider.finish(list(self.plan['modules']))
                self.report = {'directionId': self.plan['directionId'], 'summary': result['summary'],
                               'findings': result['findings'], 'presentationAdvice': result.get('presentationAdvice')}
                self.finish_request, self.report_event = finish_request, report_event
                self.media_provider.close(self.session)
                del self.plan
                del self.grant_deadline
                self.state = 'pending_finish'
                self._arm(self.clock() + 300)
            except Exception:
                self.close()
                raise
        if (finish_request, report_event) != (self.finish_request, self.report_event):
            raise ValueError('invalid completion')
        if self.state == 'pending_finish':
            self.finish_session(self.account, self.session, finish_request)
            self._check_deadline()
            self.state = 'pending_report'
        grant = self.api.completion_grant(self.account, self.session)
        self._check_deadline()
        result = self.api.report(self.account, self.session, grant, report_event, self.report)
        self.close()
        return result

    @_locked
    def close(self):
        self.generation += 1
        if self.timer:
            self.timer.cancel()
            self.timer = None
        try:
            if hasattr(self, 'session'):
                self.media_provider.close(self.session)
        finally:
            for name in ('plan', 'report', 'finish_request', 'report_event', 'account', 'session', 'deadline', 'grant_deadline'):
                if hasattr(self, name):
                    delattr(self, name)
            self.state = 'closed'
