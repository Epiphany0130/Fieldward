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
import weakref
from urllib.error import HTTPError

from authorization import verify_grant
from diagnosis_bridge import DiagnosisBridge

_replay_lock = threading.Lock()
_used_grants = {}
_provider_lock = threading.Lock()
_claimed_providers = weakref.WeakSet()


def _locked(method):
    @functools.wraps(method)
    def wrapped(self, *args, **kwargs):
        local = self._local
        depth = getattr(local, 'depth', 0)
        if depth == 0:
            local.cleanup = []
            local.cancel_after = False
            local.clear_provider = False
            local.outstanding = 0
        local.depth = depth + 1
        try:
            with self.lock:
                try:
                    return method(self, *args, **kwargs)
                finally:
                    if local.depth == 1:
                        self.cleanup_inflight += len(local.cleanup) + int(local.clear_provider)
        finally:
            local.depth -= 1
            if local.depth == 0:
                cleanup, local.cleanup = local.cleanup, []
                for session in cleanup:
                    try:
                        self.media_provider.close(session)
                    except Exception:
                        self.cleanup_failed = True
                    finally:
                        with self.lock:
                            self.cleanup_inflight -= 1
                if local.clear_provider:
                    local.clear_provider = False
                    try:
                        self.bridge.provider.clear()
                    except Exception:
                        self.cleanup_failed = True
                    finally:
                        with self.lock:
                            self.cleanup_inflight -= 1
                with self.lock:
                    self.inflight -= local.outstanding
                    local.outstanding = 0
                if local.cancel_after:
                    local.cancel_after = False
                    self.retry_cancel()
    return wrapped


class DiagnosisSession:
    def __init__(self, secret, api, media_provider, diagnosis_provider, finish_session, clock=time.time, authority=None, recovery=None):
        if not isinstance(secret, bytes) or len(secret) < 32:
            raise ValueError('invalid secret')
        if not callable(getattr(diagnosis_provider, 'clear', None)):
            raise ValueError('provider must implement clear')
        try:
            with _provider_lock:
                if diagnosis_provider in _claimed_providers:
                    raise ValueError('provider already claimed')
                _claimed_providers.add(diagnosis_provider)
        except TypeError:
            raise ValueError('provider must be independently owned') from None
        self.cleanup_failed = False
        self.secret, self.api, self.media_provider = secret, api, media_provider
        self.authority = authority
        self.recovery = recovery
        self.bridge = DiagnosisBridge(api, diagnosis_provider)
        self.finish_session, self.clock = finish_session, clock
        self.state = 'new'
        self.lock = threading.RLock()
        self._local = threading.local()
        self.timer = None
        self.generation = 0
        self.busy = False
        self.inflight = 0
        self.cleanup_inflight = 0
        self.renewing = False
        self.lease_epoch = 0
        self.turn_number = 0

    def is_settled(self):
        with self.lock:
            return self.state == 'closed' and self.inflight == 0 and self.cleanup_inflight == 0 and not self.cleanup_failed

    def provider_request_permit(self):
        with self.lock:
            if self.state == 'beginning':
                account, session = self.begin_identity
                grant = self._provider_begin_grant
            elif self.state == 'active':
                account, session, grant = self.account, self.session, self.grant
            else:
                raise ValueError('diagnosis cannot call provider')
        result = self.api.provider_start(account, session, grant)
        if not isinstance(result, dict) or result.get('started') is not True:
            raise ValueError('provider start not confirmed')

    def _arm(self, deadline):
        if self.timer:
            self.timer.cancel()
        self.generation += 1
        generation = self.generation
        self.deadline = deadline
        def expire():
            self.disconnect(expected_generation=generation)
        self.timer = threading.Timer(max(0, deadline - self.clock()), expire)
        self.timer.daemon = True
        self.timer.start()

    def _check_deadline(self):
        if self.clock() >= self.deadline:
            if self._prepare_disconnect(None) and self.state == 'pending_cancel':
                self._local.cancel_after = True
            raise ValueError('session expired')

    def _external(self, function, *args):
        # Callers hold the lock exactly once. A close or timeout invalidates the
        # result while external work is in flight.
        if self.busy:
            raise ValueError('operation in progress')
        self.busy = True
        self.inflight += 1
        self._local.outstanding += 1
        generation = self.generation
        self.lock.release()
        try:
            result = function(*args)
        finally:
            self.lock.acquire()
            self.busy = False
            if self.generation != generation or self.state in ('closed', 'pending_cancel', 'pending_beginning', 'pending_unknown'):
                self._local.clear_provider = True
        if self.generation != generation or self.state == 'closed':
            raise ValueError('session closed')
        if hasattr(self, 'deadline'):
            self._check_deadline()
        return result

    @_locked
    def begin(self, account, session, grant, mode, ticket=None):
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
        if self.authority is not None:
            if ticket is None:
                ticket = self.authority.issue(account, session, grant)
            expires = self.authority.consume(ticket, account, session, grant)
        elif ticket is not None:
            raise ValueError('ticket requires shared authority')
        else:
            digest = hashlib.sha256(body).digest()
            with _replay_lock:
                for key, deadline in list(_used_grants.items()):
                    if deadline <= now:
                        del _used_grants[key]
                if digest in _used_grants:
                    raise ValueError('grant already used')
                _used_grants[digest] = expires
        self.state = 'beginning'
        self.begin_identity = (account, session)
        self._provider_begin_grant = grant
        if self.recovery is not None:
            self.operation = str(uuid.uuid4())
            self.recovery.remember(account, session, self.operation)
        def fetch_context():
            try:
                if self.recovery is not None:
                    registered = self.api.register_diagnosis_operation(account, session, grant, self.operation)
                    epoch = registered.get('epoch') if isinstance(registered, dict) else None
                    if type(epoch) is not int or epoch < 0:
                        raise ValueError('invalid registration')
                context = self.api.context(account, session, grant)
                if self.recovery is not None and (not isinstance(context, dict) or context.get('epoch') != epoch):
                    raise ValueError('stale context')
            except Exception:
                with self.lock:
                    if self.state in ('beginning', 'pending_beginning') and self.recovery is not None:
                        self.pending_cancel = (*self.begin_identity, self.operation)
                        del self.begin_identity
                        self.state = 'pending_cancel'
                    elif self.state in ('beginning', 'pending_beginning'):
                        self.pending_unknown = self.begin_identity
                        del self.begin_identity
                        self.state = 'pending_unknown'
                raise
            late = False
            with self.lock:
                if self.state == 'beginning' and (not isinstance(context, dict) or type(context.get('epoch')) is not int or context['epoch'] < 0):
                    self.pending_unknown = self.begin_identity
                    del self.begin_identity
                    self.state = 'pending_unknown'
                if self.state == 'pending_beginning':
                    epoch = context.get('epoch') if isinstance(context, dict) else None
                    if type(epoch) is int and epoch >= 0:
                        self.pending_cancel = (account, session, epoch)
                        del self.begin_identity
                        self.state = 'pending_cancel'
                        late = True
                    else:
                        self.pending_unknown = self.begin_identity
                        del self.begin_identity
                        self.state = 'pending_unknown'
            if late:
                self.retry_cancel()
            return context
        try:
            context = self._external(fetch_context)
            self.begin_epoch = context.get('epoch')
            self._external(self.provider_request_permit)
            plan = self._external(self.bridge.plan, context)
        except Exception:
            if self._prepare_disconnect(None) and self.state == 'pending_cancel':
                self._local.cancel_after = True
            raise
        if self.clock() >= expires:
            if self._prepare_disconnect(None) and self.state == 'pending_cancel':
                self._local.cancel_after = True
            raise ValueError('session expired')
        try:
            capabilities = self._external(self.media_provider.open, session, mode)
            if self.clock() >= expires:
                raise ValueError('session expired')
        except Exception:
            self._local.cleanup.append(session)
            if self._prepare_disconnect(None) and self.state == 'pending_cancel':
                self._local.cancel_after = True
            raise
        self.account, self.session, self.plan, self.grant = account, session, plan, grant
        self._provider_begin_grant = None
        del self.begin_identity, self.begin_epoch
        self.grant_deadline = expires
        self.state = 'active'
        self.idle_deadline = self.clock() + 30
        self._arm(min(expires, self.idle_deadline))
        return {'plan': copy.deepcopy(plan), 'capabilities': capabilities}

    def renew_grant(self):
        """Refresh only an active local-test session; a late response cannot reopen it."""
        with self.lock:
            if self.state != 'active' or self.busy or self.renewing:
                return False
            self.renewing = True
            self.inflight += 1
            identity = (self.account, self.session, self.grant)
            epoch = self.lease_epoch
        try:
            fresh = self.api.renew_grant(*identity)
            now = self.clock()
            if not verify_grant(self.secret, fresh, identity[0], identity[1], now=now):
                raise ValueError('invalid renewal')
            body = base64.urlsafe_b64decode(fresh.split('.')[0] + '===')
            expires = int(body.decode('ascii').split(':')[2])
            if expires - now > 300:
                raise ValueError('invalid renewal lifetime')
            with self.lock:
                now = self.clock()
                if (self.state != 'active' or self.lease_epoch != epoch or self.busy
                        or self.grant != identity[2] or now >= self.deadline):
                    return False
                if not verify_grant(self.secret, fresh, identity[0], identity[1], now=now) or expires < self.grant_deadline:
                    raise ValueError('renewal reduced grant lifetime')
                self.grant, self.grant_deadline = fresh, expires
                self._arm(min(expires, self.idle_deadline))
                return True
        finally:
            with self.lock:
                self.renewing = False
                self.inflight -= 1

    @_locked
    def media(self, data):
        if self.state != 'active':
            raise ValueError('session is not active')
        self._check_deadline()
        session = self.session
        try:
            self._external(self.media_provider.cache, session, data, None)
        except Exception:
            self._local.cleanup.append(session)
            self.close()
            raise
        self.idle_deadline = self.clock() + 30
        self._arm(min(self.grant_deadline, self.idle_deadline))

    @_locked
    def remember_local_checkpoint(self, summary):
        if self.state != 'active':
            raise ValueError('session is not active')
        self.bridge.provider.remember_checkpoint(summary)

    @_locked
    def observe(self, points):
        if self.state != 'active':
            raise ValueError('session is not active')
        self._check_deadline()
        if (not isinstance(points, list) or len(points) > 4
                or any(not isinstance(point, str) or not point.strip() or len(point) > 500 for point in points)):
            raise ValueError('invalid evidence')
        self.turn_number += 1
        if points:
            self._external(self.provider_request_permit)
            observe_turn = getattr(self.bridge.provider, 'observe_turn', None)
            if callable(observe_turn):
                self._external(observe_turn, list(points), self.turn_number)
            else:
                self._external(self.bridge.provider.observe, list(points))
        self.idle_deadline = self.clock() + 30
        self._arm(min(self.grant_deadline, self.idle_deadline))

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
                self._external(self.provider_request_permit)
                result = self._external(self.bridge.provider.finish, list(self.plan['modules']))
                self.report = self.bridge.build_report(self.plan, result)
                if self.recovery is not None:
                    self.recovery.stage_report(self.operation, finish_request, report_event, self.plan['epoch'], self.report)
                self.finish_request, self.report_event = finish_request, report_event
                self.epoch = self.plan['epoch']
                del self.plan
                del self.grant_deadline
                self.state = 'pending_finish'
                self._arm(self.clock() + 300)
                self._external(self.media_provider.close, self.session)
            except Exception:
                if self.recovery is not None and self.state == 'pending_finish':
                    self.recovery.defer_staged(self.operation)
                self.close()
                raise
        if (finish_request, report_event) != (self.finish_request, self.report_event):
            raise ValueError('invalid completion')
        atomic = getattr(self.api, 'complete_diagnosis', None)
        if callable(atomic):
            attempted = getattr(self, 'atomic_attempted', False)
            self.atomic_attempted = True
            try:
                result = self._external(atomic, self.account, self.session, self.grant, finish_request,
                                        report_event, self.report, self.epoch)
            except HTTPError as error:
                if error.code != 401 or not attempted:
                    raise
                grant = self._external(self.api.completion_grant, self.account, self.session)
                result = self._external(atomic, self.account, self.session, grant, finish_request,
                                        report_event, self.report, self.epoch)
            if self.recovery is not None:
                self.recovery.forget(self.operation)
            self.close()
            return result
        if self.state == 'pending_finish':
            self._external(self.finish_session, self.account, self.session, self.grant, finish_request, self.epoch)
            self._check_deadline()
            self.state = 'pending_report'
        grant = self._external(self.api.completion_grant, self.account, self.session)
        self._check_deadline()
        result = self._external(self.api.report, self.account, self.session, grant, report_event, self.report, self.epoch)
        if self.recovery is not None:
            self.recovery.forget(self.operation)
        self.close()
        return result

    @_locked
    def cancel(self):
        if self.state not in ('active', 'pending_finish', 'pending_report'):
            raise ValueError('invalid cancellation')
        self._check_deadline()
        epoch = self.plan['epoch'] if self.state == 'active' else self.epoch
        if self.recovery is not None:
            result = self._external(self.api.cancel_diagnosis_operation, self.account, self.session, self.operation)
        else:
            result = self._external(self.api.cancel_diagnosis, self.account, self.session, epoch)
        if self.recovery is not None and isinstance(result, dict) and result.get('completed') is True and result.get('cancelled') is not True:
            self.recovery.forget(self.operation)
            self.close()
            raise ValueError('diagnosis already completed')
        if (not isinstance(result, dict) or result.get('cancelled') is not True
                or (self.recovery is not None and result.get('completed') is True)):
            raise ValueError('cancellation unconfirmed')
        if self.recovery is not None:
            self.recovery.forget(self.operation)
        self.close()

    def disconnect(self, expected_generation=None):
        if not self._prepare_disconnect(expected_generation):
            return False
        return self.retry_cancel() and self.is_settled()

    @_locked
    def _prepare_disconnect(self, expected_generation):
        if expected_generation is not None and expected_generation != self.generation:
            return False
        self._provider_begin_grant = None
        if self.state == 'pending_cancel':
            return True
        if self.state == 'beginning' and self.recovery is not None:
            self.generation += 1
            self._local.clear_provider = True
            self.pending_cancel = (*self.begin_identity, self.operation)
            del self.begin_identity
            self.state = 'pending_cancel'
            return True
        if self.state == 'beginning':
            self.generation += 1
            self._local.clear_provider = True
            self.state = 'pending_beginning'
            epoch = getattr(self, 'begin_epoch', None)
            if type(epoch) is int and epoch >= 0:
                self.pending_cancel = (*self.begin_identity, epoch)
                del self.begin_identity, self.begin_epoch
                self.state = 'pending_cancel'
                return True
            return False
        if self.state == 'pending_beginning':
            return False
        if self.recovery is not None and self.state in ('pending_finish', 'pending_report'):
            self.recovery.defer_staged(self.operation)
            self.close()
            return False
        if self.state not in ('active', 'pending_finish', 'pending_report'):
            self.close()
            return False
        identity = (self.account, self.session, self.operation if self.recovery is not None else (self.plan['epoch'] if self.state == 'active' else self.epoch))
        self.close()
        self.pending_cancel = identity
        self.state = 'pending_cancel'
        return True

    @_locked
    def retry_cancel(self):
        if self.state != 'pending_cancel':
            raise ValueError('no cancellation pending')
        generation, identity = self.generation, self.pending_cancel
        self.lock.release()
        try:
            result = (self.api.cancel_diagnosis_operation(*identity) if self.recovery is not None
                      else self.api.cancel_diagnosis(*identity))
        except Exception:
            result = None
        finally:
            self.lock.acquire()
        if (self.generation != generation or self.state != 'pending_cancel'
                or not isinstance(result, dict)):
            return False
        cancelled = result.get('cancelled') is True
        completed = self.recovery is not None and result.get('completed') is True
        if cancelled == completed:
            return False
        if self.recovery is not None:
            self.recovery.forget(identity[2])
        del self.pending_cancel
        self.state = 'closed'
        self.close()
        return cancelled

    @_locked
    def close(self, expected_generation=None):
        if self.state in ('pending_cancel', 'pending_beginning', 'pending_unknown'):
            return
        if expected_generation is not None and expected_generation != self.generation:
            return
        self.generation += 1
        self.lease_epoch += 1
        self._local.clear_provider = True
        if self.timer:
            self.timer.cancel()
            self.timer = None
        if hasattr(self, 'session'):
            self._local.cleanup.append(self.session)
        for name in ('plan', 'report', 'finish_request', 'report_event', 'account', 'session', 'deadline', 'idle_deadline', 'grant_deadline', 'grant', 'epoch', 'begin_identity', 'begin_epoch'):
            if hasattr(self, name):
                delattr(self, name)
        self.state = 'closed'
