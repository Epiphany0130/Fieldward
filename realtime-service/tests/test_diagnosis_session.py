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
                'route': [{'capabilityId': 'java:core'}]}
    def completion_grant(self, account, session):
        self.calls.append('grant')
        return 'completion-token'
    def report(self, account, session, token, event, report):
        self.calls.append(('report', event, report))
        if self.fail_report:
            self.fail_report = False
            raise OSError('response lost')
        return report


class Planner:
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
                                        lambda account, session, request: self.finished.append(request))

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
        def finish(account, session, request):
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

    def test_close_discards_session(self):
        self.service.begin(3, self.session, self.token, 'PHONE')
        self.service.close()
        self.assertEqual(self.media.sessions, {})
        with self.assertRaises(ValueError):
            self.service.media(b'data')
