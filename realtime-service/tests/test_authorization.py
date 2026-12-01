import base64
import hashlib
import hmac
import unittest
import uuid
from authorization import verify_grant

class AuthorizationTest(unittest.TestCase):
    def test_shared_admission_rejects_replay_across_process_authorities(self):
        from authorization import SharedGrantAuthority
        secret = b'x' * 32
        session = str(uuid.uuid4())
        body = f'42:{session}:300:{uuid.uuid4()}'.encode()
        encode = lambda value: base64.urlsafe_b64encode(value).decode().rstrip('=')
        token = encode(body) + '.' + encode(hmac.new(secret, body, hashlib.sha256).digest())
        class SharedApi:
            def __init__(self): self.used = set()
            def consume_grant(self, account, session, grant):
                key = base64.urlsafe_b64decode(grant.split('.')[0] + '===')
                if key in self.used: raise ValueError('used')
                self.used.add(key)
                return {'accepted': True}
        api = SharedApi()
        first = SharedGrantAuthority(secret, api, clock=lambda:100)
        second = SharedGrantAuthority(secret, api, clock=lambda:100)
        ticket = first.issue(42, session, token)
        self.assertEqual(first.consume(ticket, 42, session, token), 300)
        with self.assertRaises(ValueError): second.issue(42, session, token)
    def test_shared_admission_fails_closed_on_network_error_or_unconfirmed_result(self):
        from authorization import SharedGrantAuthority
        secret, session = b'x' * 32, str(uuid.uuid4())
        body = f'42:{session}:300:{uuid.uuid4()}'.encode()
        encode = lambda value: base64.urlsafe_b64encode(value).decode().rstrip('=')
        token = encode(body) + '.' + encode(hmac.new(secret, body, hashlib.sha256).digest())
        class Api:
            def consume_grant(self, *args): return {'accepted': False}
        authority = SharedGrantAuthority(secret, Api(), clock=lambda:100)
        with self.assertRaises(ValueError): authority.issue(42, session, token)
        self.assertEqual(authority.tickets, {})
        class Offline:
            def consume_grant(self, *args): raise OSError('offline')
        authority = SharedGrantAuthority(secret, Offline(), clock=lambda:100)
        with self.assertRaises(OSError): authority.issue(42, session, token)
        self.assertEqual(authority.tickets, {})
    def test_grant_with_nonce_is_accepted_and_bound(self):
        secret = b'x' * 32
        session = '00000000-0000-0000-0000-000000000001'
        body = f'42:{session}:300:00000000-0000-0000-0000-000000000002'.encode()
        encode = lambda value: base64.urlsafe_b64encode(value).decode().rstrip('=')
        grant = encode(body) + '.' + encode(hmac.new(secret, body, hashlib.sha256).digest())
        self.assertTrue(verify_grant(secret, grant, 42, session, now=100))
        self.assertFalse(verify_grant(secret, grant, 43, session, now=100))
        from authorization import GrantAuthority
        authority = GrantAuthority(secret, clock=lambda: 100)
        ticket = authority.issue(42, session, grant)
        self.assertEqual(authority.consume(ticket, 42, session, grant), 300)
        with self.assertRaises(ValueError):
            authority.issue(42, session, grant)
    def test_bound_grant(self):
        secret = b"01234567890123456789012345678901"
        session = str(uuid.uuid4())
        body = f"42:{session}:400".encode()
        encode = lambda value: base64.urlsafe_b64encode(value).rstrip(b"=").decode()
        grant = encode(body) + "." + encode(hmac.new(secret, body, hashlib.sha256).digest())
        self.assertTrue(verify_grant(secret, grant, 42, session, now=100))
        self.assertFalse(verify_grant(secret, grant, 43, session, now=100))
        self.assertFalse(verify_grant(secret, grant, 42, session, now=400))
        self.assertFalse(verify_grant(secret, grant + "x", 42, session, now=100))
