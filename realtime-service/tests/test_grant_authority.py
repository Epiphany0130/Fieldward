import concurrent.futures
import unittest
import uuid

from authorization import GrantAuthority
from test_diagnosis_session import grant


class GrantAuthorityTest(unittest.TestCase):
    def setUp(self):
        self.secret = b'x' * 32
        self.session = str(uuid.uuid4())
        self.token = grant(self.secret, 3, self.session, 150)
        self.authority = GrantAuthority(self.secret, clock=lambda: 100)

    def test_one_grant_across_entry_points(self):
        ticket = self.authority.issue(3, self.session, self.token)
        with self.assertRaises(ValueError):
            self.authority.issue(3, self.session, self.token)
        self.assertEqual(self.authority.consume(ticket, 3, self.session, self.token), 150)
        with self.assertRaises(ValueError):
            self.authority.consume(ticket, 3, self.session, self.token)

    def test_ticket_bound_to_account_and_session(self):
        ticket = self.authority.issue(3, self.session, self.token)
        with self.assertRaises(ValueError):
            self.authority.consume(ticket, 4, self.session, self.token)
        with self.assertRaises(ValueError):
            self.authority.consume(ticket, 3, self.session, self.token)

    def test_ticket_rejects_different_signed_token(self):
        ticket = self.authority.issue(3, self.session, self.token)
        tampered = self.token[:-1] + ('A' if self.token[-1] != 'A' else 'B')
        with self.assertRaises(ValueError):
            self.authority.consume(ticket, 3, self.session, tampered)

    def test_session_consumes_ticket_issued_by_another_entry(self):
        from diagnosis_session import DiagnosisSession
        from test_diagnosis_session import Api, Planner
        from fake_provider import FakeProvider
        ticket = self.authority.issue(3, self.session, self.token)
        service = DiagnosisSession(self.secret, Api(), FakeProvider(), Planner(), lambda *args: None,
                                   clock=lambda: 100, authority=self.authority)
        result = service.begin(3, self.session, self.token, 'PHONE', ticket=ticket)
        self.assertEqual(result['plan']['question'], 'Question?')
        service.close()
        other = DiagnosisSession(self.secret, Api(), FakeProvider(), Planner(), lambda *args: None,
                                 clock=lambda: 100, authority=self.authority)
        with self.assertRaises(ValueError):
            other.begin(3, self.session, self.token, 'PHONE', ticket=ticket)

    def test_transport_and_session_share_replay_authority(self):
        from transport import RealtimeTransport
        from diagnosis_session import DiagnosisSession
        from test_diagnosis_session import Api, Planner
        from fake_provider import FakeProvider
        transport = RealtimeTransport(self.secret, FakeProvider(), clock=lambda: 100, authority=self.authority)
        message = {'account_id': 3, 'session_id': self.session, 'grant': self.token}
        transport._authorize(message)
        service = DiagnosisSession(self.secret, Api(), FakeProvider(), Planner(), lambda *args: None,
                                   clock=lambda: 100, authority=self.authority)
        with self.assertRaises(ValueError):
            service.begin(3, self.session, self.token, 'PHONE')

    def test_concurrent_entry_points_have_one_winner(self):
        def attempt():
            try:
                return self.authority.issue(3, self.session, self.token)
            except ValueError:
                return None
        with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
            tickets = list(pool.map(lambda _: attempt(), range(8)))
        self.assertEqual(sum(ticket is not None for ticket in tickets), 1)
