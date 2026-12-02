import base64
import hashlib
import hmac
import time
import unittest
import uuid

from diagnosis_session import DiagnosisSession
from fake_provider import FakeProvider


def grant(secret, account, session, expiry=None):
    body = f'{account}:{session}:{expiry if expiry is not None else int(time.time()) + 60}'.encode()
    encode = lambda value: base64.urlsafe_b64encode(value).rstrip(b'=').decode()
    return encode(body) + '.' + encode(hmac.new(secret, body, hashlib.sha256).digest())


class Api:
    def __init__(self):
        self.calls = []
        self.fail_report = False
    def context(self, account, session, token):
        self.calls.append('context')
        return {'purpose': 'DIAGNOSIS', 'directionId': 'java', 'resume': 'private',
                'epoch': 0, 'route': [{'capabilityId': 'java:core'}]}
    def provider_start(self, account, session, token):
        return {'started': True}
    def cancel_diagnosis(self, account, session, epoch):
        self.calls.append(('cancel', account, session, epoch))
        return {'cancelled': True}
    def completion_grant(self, account, session):
        self.calls.append('grant')
        return 'completion-token'
    def report(self, account, session, token, event, report, epoch):
        self.calls.append(('report', event, report))
        if self.fail_report:
            self.fail_report = False
            raise OSError('response lost')
        return report


class Planner:
    def clear(self):
        if hasattr(self, 'evidence'):
            del self.evidence
    def plan(self, direction, resume, route):
        return {'modules': route, 'question': 'Question?'}
    def finish(self, modules):
        return {'summary': 'Practice', 'findings': [{'capabilityId': modules[0],
                'outcome': 'NEEDS_PRACTICE', 'highlight': 'Practice'}]}


class DiagnosisSessionTest(unittest.TestCase):
    def setUp(self):
        self.secret = b'x' * 32
        self.session = str(uuid.uuid4())
        self.token = grant(self.secret, 3, self.session)
        self.api, self.media = Api(), FakeProvider()
        self.finished = []
        self.service = DiagnosisSession(self.secret, self.api, self.media, Planner(),
                                        lambda account, session, grant, request, epoch: self.finished.append(request))

    def test_gate_rejection_prevents_injected_planner_and_report_calls(self):
        called = []
        self.service.bridge.provider.plan = lambda *args: called.append('plan')
        self.api.provider_start = lambda *args: {'started': False}
        with self.assertRaises(ValueError): self.service.begin(3, self.session, self.token, 'PHONE')
        self.assertEqual(called, [])

        fresh = DiagnosisSession(self.secret, Api(), FakeProvider(), Planner(), lambda *args: None)
        fresh_token = grant(self.secret, 3, str(uuid.uuid4()))
        import base64
        session = base64.urlsafe_b64decode(fresh_token.split('.')[0] + '===').decode().split(':')[1]
        fresh.begin(3, session, fresh_token, 'PHONE')
        fresh.bridge.provider.finish = lambda *args: called.append('finish')
        fresh.api.provider_start = lambda *args: {'started': False}
        with self.assertRaises(ValueError): fresh.complete('finish', 'report')
        self.assertEqual(called, [])

    def test_invalid_findings_are_rejected_before_session_completion(self):
        self.service.begin(3, self.session, self.token, 'PHONE')
        self.service.bridge.provider.finish = lambda modules: {'summary': 'invalid', 'findings': [
            {'capabilityId': 'other', 'outcome': 'PASSED', 'highlight': 'x'}]}
        with self.assertRaises(ValueError):
            self.service.complete('finish-id', 'report-id')
        self.assertEqual(self.finished, [])
        self.assertFalse(any(isinstance(call, tuple) and call[0] == 'report' for call in self.api.calls))

    def test_malformed_report_is_rejected_before_finishing_session(self):
        self.service.begin(3, self.session, self.token, 'PHONE')
        self.service.bridge.provider.finish = lambda modules: {'summary': 'ok', 'findings': [
            {'capabilityId': modules[0], 'outcome': 'UNKNOWN', 'highlight': 'x'}]}
        with self.assertRaises(ValueError):
            self.service.complete('finish-id', 'report-id')
        self.assertEqual(self.finished, [])

    def test_report_length_uses_java_utf16_units(self):
        self.service.begin(3, self.session, self.token, 'PHONE')
        self.service.bridge.provider.finish = lambda modules: {'summary': '😀' * 1001, 'findings': []}
        with self.assertRaises(ValueError):
            self.service.complete('finish-id', 'report-id')
        self.assertEqual(self.finished, [])

    def test_atomic_completion_retries_identical_payload_without_separate_finish(self):
        calls = []
        def atomic(*args):
            calls.append(args)
            if len(calls) == 1:
                raise OSError('response lost')
            return args[5]
        self.api.complete_diagnosis = atomic
        self.service.begin(3, self.session, self.token, 'PHONE')
        with self.assertRaises(OSError):
            self.service.complete('finish-id', 'report-id')
        self.service.complete('finish-id', 'report-id')
        self.assertEqual(calls[0], calls[1])
        self.assertEqual(self.finished, [])

    def test_atomic_retry_recovers_after_original_grant_expires(self):
        from urllib.error import HTTPError
        calls = []
        def atomic(*args):
            calls.append(args)
            if len(calls) == 1:
                raise OSError('response lost')
            if args[2] != 'completion-token':
                raise HTTPError('http://localhost', 401, 'expired', {}, None)
            return args[5]
        self.api.complete_diagnosis = atomic
        self.service.begin(3, self.session, self.token, 'PHONE')
        with self.assertRaises(OSError):
            self.service.complete('finish-id', 'report-id')
        self.service.complete('finish-id', 'report-id')
        self.assertEqual(calls[-1][2], 'completion-token')
        self.assertEqual(calls[0][3:], calls[-1][3:])

    def test_expired_retry_does_not_bypass_uncompleted_session(self):
        from urllib.error import HTTPError
        calls = []
        def atomic(*args):
            calls.append(args)
            raise HTTPError('http://localhost', 401, 'expired', {}, None)
        self.api.complete_diagnosis = atomic
        self.api.completion_grant = lambda account, session: (_ for _ in ()).throw(ValueError('not completed'))
        self.service.begin(3, self.session, self.token, 'PHONE')
        with self.assertRaises(HTTPError): self.service.complete('finish-id', 'report-id')
        with self.assertRaises(ValueError): self.service.complete('finish-id', 'report-id')
        self.assertEqual(len(calls), 2)

    def test_authenticated_lifecycle_and_retry_same_report(self):
        self.service.begin(3, self.session, self.token, 'PHONE')
        self.service.media(b'private media')
        self.api.fail_report = True
        with self.assertRaises(OSError):
            self.service.complete('finish-id', 'report-id')
        self.assertEqual(self.media.sessions, {})
        report = self.service.complete('finish-id', 'report-id')
        self.assertEqual(report['directionId'], 'java')
        self.assertEqual(self.finished, ['finish-id'])
        reports = [call for call in self.api.calls if isinstance(call, tuple)]
        self.assertEqual(reports[0], reports[1])
        self.assertEqual(self.api.calls.count('grant'), 2)

    def test_renewal_updates_authorization_without_reviving_closed_session(self):
        self.service.begin(3, self.session, self.token, 'PHONE')
        fresh = grant(self.secret, 3, self.session, int(time.time()) + 240)
        self.api.renew_grant = lambda account, session, old: fresh
        self.assertTrue(self.service.renew_grant())
        self.assertEqual(self.service.grant, fresh)
        self.service.close()
        self.assertFalse(self.service.renew_grant())

    def test_late_renewal_after_close_cannot_reopen_or_retain_grant(self):
        import threading
        self.service.begin(3, self.session, self.token, 'PHONE')
        started, release = threading.Event(), threading.Event()
        def slow(*args):
            started.set(); release.wait(2)
            return grant(self.secret, 3, self.session, int(time.time()) + 240)
        self.api.renew_grant = slow
        results = []
        worker = threading.Thread(target=lambda: results.append(self.service.renew_grant()))
        worker.start(); self.assertTrue(started.wait(1))
        self.service.close(); release.set(); worker.join(2)
        self.assertEqual(results, [False])
        self.assertEqual(self.service.state, 'closed')
        self.assertFalse(hasattr(self.service, 'grant'))

    def test_equal_expiry_renewal_is_valid_and_does_not_extend_idle(self):
        now = [100]
        self.service.clock = lambda: now[0]
        old = grant(self.secret, 3, self.session, 200)
        self.service.begin(3, self.session, old, 'PHONE')
        before_idle = self.service.idle_deadline
        self.api.renew_grant = lambda *_: grant(self.secret, 3, self.session, 200)
        now[0] = 105
        self.assertTrue(self.service.renew_grant())
        self.assertEqual(self.service.grant_deadline, 200)
        self.assertEqual(self.service.idle_deadline, before_idle)
        self.assertEqual(self.service.deadline, before_idle)
        self.service.close()

    def test_renewal_cannot_revive_when_lock_wait_passes_deadline(self):
        import threading
        now = [100]
        self.service.clock = lambda: now[0]
        old = grant(self.secret, 3, self.session, 200)
        self.service.begin(3, self.session, old, 'PHONE')
        request, release = threading.Event(), threading.Event()
        def renew(*_):
            request.set(); release.wait(2)
            return grant(self.secret, 3, self.session, 250)
        self.api.renew_grant = renew
        result = []
        worker = threading.Thread(target=lambda: result.append(self.service.renew_grant()))
        worker.start(); self.assertTrue(request.wait(1))
        with self.service.lock:
            release.set()
            time.sleep(.03)
            now[0] = 131
        worker.join(2)
        self.assertEqual(result, [False])
        self.assertEqual(self.service.grant, old)
        self.service.close()

    def test_invalid_grant_never_opens_or_fetches_context(self):
        with self.assertRaises(ValueError):
            self.service.begin(4, self.session, self.token, 'PHONE')
        self.assertEqual(self.api.calls, [])
        self.assertEqual(self.media.sessions, {})

    def test_failures_clean_media_and_cannot_change_retry_identity(self):
        self.service.begin(3, self.session, self.token, 'VIDEO')
        self.api.fail_report = True
        with self.assertRaises(OSError):
            self.service.complete('finish-id', 'report-id')
        with self.assertRaises(ValueError):
            self.service.complete('different', 'report-id')
        self.assertEqual(self.media.sessions, {})

    def test_finish_failure_can_retry_and_cleanup_precedes_finish(self):
        def finish(account, session, grant, request, epoch):
            self.assertEqual(self.media.sessions, {})
            self.finished.append(request)
            if len(self.finished) == 1:
                raise OSError('response lost')
        self.service.finish_session = finish
        self.service.begin(3, self.session, self.token, 'PHONE')
        with self.assertRaises(OSError):
            self.service.complete('finish-id', 'report-id')
        self.service.complete('finish-id', 'report-id')
        self.assertEqual(self.finished, ['finish-id', 'finish-id'])

    def test_media_failure_closes_provider(self):
        self.service.begin(3, self.session, self.token, 'PHONE')
        self.media.cache = lambda *args: (_ for _ in ()).throw(OSError('media failure'))
        with self.assertRaises(OSError):
            self.service.media(b'data')
        self.assertEqual(self.media.sessions, {})

    def test_open_failure_closes_partially_open_media(self):
        def broken_open(session, mode):
            self.media.sessions[session] = 1
            raise OSError('open failed')
        self.media.open = broken_open
        with self.assertRaises(OSError):
            self.service.begin(3, self.session, self.token, 'PHONE')
        self.assertEqual(self.media.sessions, {})
        self.assertFalse(hasattr(self.service, 'plan'))

    def test_planner_failure_drops_identity_and_plan(self):
        self.service.begin(3, self.session, self.token, 'PHONE')
        self.service.bridge.provider.finish = lambda modules: (_ for _ in ()).throw(OSError())
        with self.assertRaises(OSError): self.service.complete('finish', 'event')
        self.assertEqual(self.media.sessions, {})
        self.assertFalse(hasattr(self.service, 'plan'))
        self.assertFalse(hasattr(self.service, 'account'))

    def test_replay_rejected_across_instances(self):
        self.service.begin(3, self.session, self.token, 'PHONE')
        other = DiagnosisSession(self.secret, self.api, FakeProvider(), Planner(), lambda *args: None)
        with self.assertRaises(ValueError): other.begin(3, self.session, self.token, 'PHONE')
        self.service.close()

    def test_long_grant_rejected(self):
        token = grant(self.secret, 3, self.session, int(time.time()) + 301)
        with self.assertRaises(ValueError): self.service.begin(3, self.session, token, 'PHONE')

    def test_expired_grant_closes_before_media_or_completion(self):
        now = [int(time.time())]
        token = grant(self.secret, 3, self.session, now[0] + 1)
        self.service.clock = lambda: now[0]
        self.service.begin(3, self.session, token, 'PHONE')
        now[0] += 2
        with self.assertRaises(ValueError): self.service.media(b'x')
        self.assertEqual(self.media.sessions, {})
        self.assertFalse(hasattr(self.service, 'plan'))

    def test_idle_deadline_rejects_completion(self):
        now = [int(time.time())]
        self.service.clock = lambda: now[0]
        self.service.begin(3, self.session, self.token, 'PHONE')
        now[0] += 31
        with self.assertRaises(ValueError): self.service.complete('finish', 'event')
        self.assertEqual(self.media.sessions, {})
        self.assertEqual(self.finished, [])

    def test_pending_timeout_cleans_without_retry(self):
        import threading
        self.service.begin(3, self.session, self.token, 'PHONE')
        self.api.fail_report = True
        with self.assertRaises(OSError): self.service.complete('finish', 'event')
        self.service._arm(self.service.clock() + .01)
        threading.Event().wait(.1)
        self.assertEqual(self.service.state, 'closed')
        self.assertFalse(hasattr(self.service, 'report'))
        self.assertFalse(hasattr(self.service, 'account'))

    def test_expired_pending_retry_cleans_state(self):
        now = [int(time.time())]
        self.service.clock = lambda: now[0]
        self.service.begin(3, self.session, self.token, 'PHONE')
        self.api.fail_report = True
        with self.assertRaises(OSError): self.service.complete('finish', 'event')
        self.assertFalse(hasattr(self.service, 'plan'))
        now[0] += 301
        with self.assertRaises(ValueError): self.service.complete('finish', 'event')
        self.assertFalse(hasattr(self.service, 'report'))
        self.assertFalse(hasattr(self.service, 'account'))

    def test_close_during_context_drops_late_result(self):
        import threading
        entered, release, closed = threading.Event(), threading.Event(), threading.Event()
        original = self.api.context
        def context(*args):
            entered.set()
            release.wait(2)
            return original(*args)
        self.api.context = context
        errors = []
        def begin():
            try:
                self.service.begin(3, self.session, self.token, 'PHONE')
            except Exception as exc:
                errors.append(exc)
        worker = threading.Thread(target=begin, daemon=True)
        worker.start()
        self.assertTrue(entered.wait(1))
        closer = threading.Thread(target=lambda: (self.service.close(), closed.set()), daemon=True)
        closer.start()
        try:
            self.assertTrue(closed.wait(.2), 'close blocked by context call')
        finally:
            release.set()
            worker.join(2)
            closer.join(2)
        self.assertEqual(self.service.state, 'closed')
        self.assertEqual(self.media.sessions, {})
        self.assertTrue(errors)

    def test_close_during_finish_does_not_handoff_report(self):
        import threading
        entered, release = threading.Event(), threading.Event()
        self.service.begin(3, self.session, self.token, 'PHONE')
        original = self.service.bridge.provider.finish
        def finish(modules):
            entered.set()
            release.wait(2)
            return original(modules)
        self.service.bridge.provider.finish = finish
        errors = []
        def complete():
            try:
                self.service.complete('finish', 'event')
            except Exception as exc:
                errors.append(exc)
        worker = threading.Thread(target=complete, daemon=True)
        worker.start()
        self.assertTrue(entered.wait(1))
        self.service.close()
        release.set()
        worker.join(2)
        self.assertTrue(errors)
        self.assertEqual(self.finished, [])
        self.assertFalse(any(isinstance(call, tuple) for call in self.api.calls))
        self.assertEqual(self.media.sessions, {})

    def test_observation_is_bounded_and_passed_to_provider(self):
        received = []
        self.service.bridge.provider.observe = received.append
        self.service.begin(3, self.session, self.token, 'PHONE')
        self.service.observe(['Synthetic evidence'])
        self.assertEqual(received, [['Synthetic evidence']])
        with self.assertRaises(ValueError):
            self.service.observe(['x' * 501])
        self.assertEqual(len(received), 1)
        self.service.close()

    def test_empty_observation_refreshes_deadline_without_provider_write(self):
        now = [int(time.time())]
        self.service.clock = lambda: now[0]
        received = []
        self.service.bridge.provider.observe = received.append
        self.service.begin(3, self.session, self.token, 'PHONE')
        previous_deadline = self.service.deadline
        now[0] += 10
        self.service.observe([])
        self.assertEqual(received, [])
        self.assertEqual(self.service.deadline, previous_deadline + 10)
        now[0] = self.service.deadline
        with self.assertRaises(ValueError):
            self.service.observe([])
        self.assertEqual(received, [])

    def test_media_close_does_not_hold_session_lock(self):
        import threading
        entered, release, checked = threading.Event(), threading.Event(), threading.Event()
        self.service.begin(3, self.session, self.token, 'PHONE')
        original = self.media.close
        def close(session):
            entered.set()
            release.wait(2)
            original(session)
        self.media.close = close
        worker = threading.Thread(target=self.service.close, daemon=True)
        worker.start()
        self.assertTrue(entered.wait(1))
        def inspect():
            with self.service.lock:
                checked.set()
        reader = threading.Thread(target=inspect, daemon=True)
        reader.start()
        try:
            self.assertTrue(checked.wait(.2), 'media close held session lock')
            self.assertEqual(self.service.state, 'closed')
        finally:
            release.set()
            worker.join(2)
            reader.join(2)
        self.assertEqual(self.media.sessions, {})

    def test_close_during_completion_grant_prevents_report_submission(self):
        import threading
        entered, release = threading.Event(), threading.Event()
        self.service.begin(3, self.session, self.token, 'PHONE')
        def grant(*args):
            entered.set()
            release.wait(2)
            return 'late-grant'
        self.api.completion_grant = grant
        errors = []
        def complete():
            try:
                self.service.complete('finish', 'event')
            except Exception as exc:
                errors.append(exc)
        worker = threading.Thread(target=complete, daemon=True)
        worker.start()
        self.assertTrue(entered.wait(1))
        self.service.close()
        release.set()
        worker.join(2)
        self.assertTrue(errors)
        self.assertFalse(any(isinstance(call, tuple) for call in self.api.calls))

    def test_late_cache_is_cleaned_after_close(self):
        import threading
        entered, release = threading.Event(), threading.Event()
        self.service.begin(3, self.session, self.token, 'PHONE')
        def cache(session, data, extra):
            entered.set()
            release.wait(2)
            self.media.sessions[session] = data
        self.media.cache = cache
        errors = []
        def media():
            try: self.service.media(b'data')
            except Exception as exc: errors.append(exc)
        worker = threading.Thread(target=media, daemon=True)
        worker.start()
        self.assertTrue(entered.wait(1))
        self.service.close()
        release.set()
        worker.join(2)
        self.assertTrue(errors)
        self.assertEqual(self.media.sessions, {})

    def test_expiry_during_media_open_never_returns_plan(self):
        now = [int(time.time())]
        self.service.clock = lambda: now[0]
        token = grant(self.secret, 3, self.session, now[0] + 1)
        original = self.media.open
        def open_media(session, mode):
            result = original(session, mode)
            now[0] += 2
            return result
        self.media.open = open_media
        with self.assertRaises(ValueError):
            self.service.begin(3, self.session, token, 'PHONE')
        self.assertEqual(self.media.sessions, {})
        self.assertEqual(self.service.state, 'closed')
        self.assertIn(('cancel', 3, self.session, 0), self.api.calls)

    def test_cancel_requires_server_confirmation_before_cleanup(self):
        self.service.begin(3, self.session, self.token, 'PHONE')
        self.service.cancel()
        self.assertEqual(self.api.calls[-1], ('cancel', 3, self.session, 0))
        self.assertEqual(self.service.state, 'closed')
        self.assertEqual(self.media.sessions, {})

    def test_unconfirmed_cancel_does_not_claim_success(self):
        self.service.begin(3, self.session, self.token, 'PHONE')
        self.api.cancel_diagnosis = lambda *args: {'cancelled': False}
        with self.assertRaises(ValueError): self.service.cancel()
        self.assertEqual(self.service.state, 'active')
        self.service.close()

    def test_disconnect_with_unavailable_cancel_keeps_retry_identity(self):
        self.service.begin(3, self.session, self.token, 'PHONE')
        self.api.cancel_diagnosis = lambda *args: (_ for _ in ()).throw(OSError('offline'))
        self.assertFalse(self.service.disconnect())
        self.assertEqual(self.service.state, 'pending_cancel')
        self.assertEqual(self.media.sessions, {})
        self.assertFalse(hasattr(self.service, 'plan'))
        self.assertFalse(hasattr(self.service, 'grant'))
        calls = []
        self.api.cancel_diagnosis = lambda account, session, epoch: calls.append((account, session, epoch)) or {'cancelled': True}
        self.assertTrue(self.service.retry_cancel())
        self.assertEqual(calls, [(3, self.session, 0)])
        self.assertEqual(self.service.state, 'closed')

    def test_disconnect_confirms_server_cancellation(self):
        self.service.begin(3, self.session, self.token, 'PHONE')
        self.assertTrue(self.service.disconnect())
        self.assertEqual(self.service.state, 'closed')
        self.assertEqual(self.media.sessions, {})

    def test_disconnect_during_provider_work_keeps_pending_cancellation(self):
        import threading
        entered, release = threading.Event(), threading.Event()
        self.service.begin(3, self.session, self.token, 'PHONE')
        def finish(modules):
            entered.set()
            release.wait(2)
            return {'summary': 'late', 'findings': []}
        self.service.bridge.provider.finish = finish
        def complete():
            try: self.service.complete('finish', 'event')
            except Exception: pass
        worker = threading.Thread(target=complete, daemon=True)
        worker.start()
        self.assertTrue(entered.wait(1))
        self.assertFalse(self.service.disconnect())
        release.set()
        worker.join(2)
        self.assertTrue(self.service.is_settled())
        self.assertEqual(self.finished, [])

    def test_deadline_check_cancels_epoch_before_discarding_identity(self):
        now = [int(time.time())]
        self.service.clock = lambda: now[0]
        token = grant(self.secret, 3, self.session, now[0] + 1)
        self.service.begin(3, self.session, token, 'PHONE')
        now[0] += 2
        with self.assertRaises(ValueError): self.service.media(b'data')
        self.assertIn(('cancel', 3, self.session, 0), self.api.calls)

    def test_disconnect_during_context_cancels_when_epoch_arrives(self):
        import threading
        entered, release, cancelled = threading.Event(), threading.Event(), threading.Event()
        original_context, original_cancel = self.api.context, self.api.cancel_diagnosis
        def context(*args):
            entered.set()
            release.wait(2)
            return original_context(*args)
        def cancel(*args):
            result = original_cancel(*args)
            cancelled.set()
            return result
        self.api.context, self.api.cancel_diagnosis = context, cancel
        def begin():
            try: self.service.begin(3, self.session, self.token, 'PHONE')
            except Exception: pass
        worker = threading.Thread(target=begin, daemon=True)
        worker.start()
        self.assertTrue(entered.wait(1))
        self.assertFalse(self.service.disconnect())
        self.assertEqual(self.service.state, 'pending_beginning')
        release.set()
        worker.join(2)
        self.assertTrue(cancelled.wait(1))
        self.assertEqual(self.service.state, 'closed')
        self.assertEqual(self.media.sessions, {})

    def test_late_observation_is_cleared_after_close(self):
        import threading
        entered, release = threading.Event(), threading.Event()
        stored = []
        def observe(points):
            entered.set()
            release.wait(2)
            stored.extend(points)
        self.service.bridge.provider.observe = observe
        self.service.bridge.provider.clear = stored.clear
        self.service.begin(3, self.session, self.token, 'PHONE')
        def run():
            try: self.service.observe(['synthetic evidence'])
            except Exception: pass
        worker = threading.Thread(target=run, daemon=True)
        worker.start()
        self.assertTrue(entered.wait(1))
        self.service.close()
        release.set()
        worker.join(2)
        self.assertEqual(stored, [])

    def test_late_plan_is_cleared_and_epoch_cancelled(self):
        import threading
        entered, release = threading.Event(), threading.Event()
        stored = []
        original = self.service.bridge.provider.plan
        def plan(*args):
            entered.set()
            release.wait(2)
            stored.append('synthetic plan')
            return original(*args)
        self.service.bridge.provider.plan = plan
        self.service.bridge.provider.clear = stored.clear
        def begin():
            try: self.service.begin(3, self.session, self.token, 'PHONE')
            except Exception: pass
        worker = threading.Thread(target=begin, daemon=True)
        worker.start()
        self.assertTrue(entered.wait(1))
        self.assertFalse(self.service.disconnect())
        release.set()
        worker.join(2)
        self.assertEqual(stored, [])
        self.assertIn(('cancel', 3, self.session, 0), self.api.calls)
        self.assertTrue(self.service.is_settled())

    def test_disconnected_context_failure_retains_unknown_cancellation(self):
        import threading
        entered, release = threading.Event(), threading.Event()
        def context(*args):
            entered.set()
            release.wait(2)
            raise OSError('offline')
        self.api.context = context
        def begin():
            try: self.service.begin(3, self.session, self.token, 'PHONE')
            except Exception: pass
        worker = threading.Thread(target=begin, daemon=True)
        worker.start()
        self.assertTrue(entered.wait(1))
        self.assertFalse(self.service.disconnect())
        release.set()
        worker.join(2)
        self.assertEqual(self.service.state, 'pending_unknown')
        self.assertEqual(self.service.pending_unknown, (3, self.session))
        self.assertFalse(hasattr(self.service, 'grant'))

    def test_disconnected_invalid_context_epoch_is_unknown(self):
        import threading
        entered, release = threading.Event(), threading.Event()
        def context(*args):
            entered.set()
            release.wait(2)
            return {'epoch': None}
        self.api.context = context
        def begin():
            try: self.service.begin(3, self.session, self.token, 'PHONE')
            except Exception: pass
        worker = threading.Thread(target=begin, daemon=True)
        worker.start()
        self.assertTrue(entered.wait(1))
        self.assertFalse(self.service.disconnect())
        release.set()
        worker.join(2)
        self.assertEqual(self.service.state, 'pending_unknown')
        self.assertEqual(self.service.pending_unknown, (3, self.session))

    def test_provider_must_support_clear_and_cannot_be_shared(self):
        provider = Planner()
        service = DiagnosisSession(self.secret, self.api, FakeProvider(), provider, lambda *args: None)
        with self.assertRaises(ValueError):
            DiagnosisSession(self.secret, self.api, FakeProvider(), provider, lambda *args: None)
        with self.assertRaises(ValueError):
            DiagnosisSession(self.secret, self.api, FakeProvider(), object(), lambda *args: None)
        service.close()

    def test_cleanup_failures_do_not_prevent_server_cancellation(self):
        self.service.begin(3, self.session, self.token, 'PHONE')
        self.media.close = lambda *args: (_ for _ in ()).throw(OSError('close failed'))
        self.service.bridge.provider.clear = lambda: (_ for _ in ()).throw(OSError('clear failed'))
        self.assertFalse(self.service.disconnect())
        self.assertTrue(self.service.cleanup_failed)
        self.assertIn(('cancel', 3, self.session, 0), self.api.calls)

    def test_direct_context_failure_marks_unknown_without_waiting_for_callback(self):
        self.api.context = lambda *args: (_ for _ in ()).throw(OSError('offline'))
        with self.assertRaises(OSError):
            self.service.begin(3, self.session, self.token, 'PHONE')
        self.assertEqual(self.service.state, 'pending_unknown')
        self.assertEqual(self.service.pending_unknown, (3, self.session))
        self.assertFalse(hasattr(self.service, 'grant'))

    def test_inflight_cleanup_prevents_settled_after_concurrent_cancel(self):
        import threading
        entered, release = threading.Event(), threading.Event()
        self.service.begin(3, self.session, self.token, 'PHONE')
        original_close = self.media.close
        def close(session):
            entered.set()
            release.wait(2)
            original_close(session)
        self.media.close = close
        def disconnect():
            try: self.service.disconnect()
            except ValueError: pass
        worker = threading.Thread(target=disconnect, daemon=True)
        worker.start()
        self.assertTrue(entered.wait(1))
        try:
            self.assertTrue(self.service.retry_cancel())
            self.assertFalse(self.service.is_settled())
        finally:
            release.set()
            worker.join(2)
        self.assertTrue(self.service.is_settled())

    def test_inflight_failed_clear_stays_unsettled_after_cancel(self):
        import threading
        entered, release = threading.Event(), threading.Event()
        self.service.begin(3, self.session, self.token, 'PHONE')
        calls = []
        def clear():
            calls.append(True)
            if len(calls) == 1:
                entered.set()
                release.wait(2)
                raise OSError('clear failed')
        self.service.bridge.provider.clear = clear
        def disconnect():
            try: self.service.disconnect()
            except ValueError: pass
        worker = threading.Thread(target=disconnect, daemon=True)
        worker.start()
        self.assertTrue(entered.wait(1))
        try:
            self.assertTrue(self.service.retry_cancel())
            self.assertFalse(self.service.is_settled())
        finally:
            release.set()
            worker.join(2)
        self.assertTrue(self.service.cleanup_failed)
        self.assertFalse(self.service.is_settled())

    def test_close_discards_session(self):
        self.service.begin(3, self.session, self.token, 'PHONE')
        self.service.close()
        self.assertEqual(self.media.sessions, {})
        with self.assertRaises(ValueError):
            self.service.media(b'data')

class OpeningTimeTest(unittest.TestCase):
    def test_student_gets_the_full_idle_window_after_model_finishes_planning(self):
        secret = b'x' * 32
        identifier = str(uuid.uuid4())
        now = [100]
        planner = Planner()
        def plan(direction, resume, route):
            now[0] = 111
            return {'modules':route, 'question':'Q?'}
        planner.plan = plan
        session = DiagnosisSession(secret, Api(), FakeProvider(), planner, lambda *args:None, clock=lambda:now[0])
        try:
            session.begin(3, identifier, grant(secret,3,identifier,220),'PHONE')
            self.assertEqual(session.idle_deadline,141)
        finally:
            session.close()
