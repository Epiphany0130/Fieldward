"""Verify short-lived Java session grants before accepting a session."""
import base64
import hashlib
import hmac
import time
import uuid


def verify_grant(secret, grant, account_id, session_id, now=None):
    if len(secret) < 32:
        return False
    try:
        encoded, signature = grant.split(".")
        decode = lambda part: base64.b64decode(part + "=" * (-len(part) % 4), altchars=b"-_", validate=True)
        body = decode(encoded)
        if not hmac.compare_digest(hmac.new(secret, body, hashlib.sha256).digest(), decode(signature)):
            return False
        claims = body.decode("ascii").split(":")
        if len(claims) not in (3, 4):
            return False
        account, session, expires = claims[:3]
        if len(claims) == 4:
            uuid.UUID(claims[3])
        return int(account) == account_id and uuid.UUID(session) == uuid.UUID(session_id) and int(expires) > (time.time() if now is None else now)
    except (ValueError, TypeError, UnicodeError):
        return False


class GrantAuthority:
    """Process-local, injected grant replay authority; not a distributed store."""
    def __init__(self, secret, clock=time.time):
        import threading
        if not isinstance(secret, bytes) or len(secret) < 32:
            raise ValueError('invalid secret')
        self.secret, self.clock = secret, clock
        self.lock = threading.Lock()
        self.used, self.tickets = {}, {}

    def issue(self, account, session, grant):
        if type(account) is not int or account <= 0 or not isinstance(session, str) or not isinstance(grant, str):
            raise ValueError('invalid grant')
        try:
            session = str(uuid.UUID(session))
            now = self.clock()
            if not verify_grant(self.secret, grant, account, session, now):
                raise ValueError('invalid grant')
            body = base64.urlsafe_b64decode(grant.split('.')[0] + '===')
            expires = int(body.decode('ascii').split(':')[2])
            if expires - now > 300:
                raise ValueError('invalid grant lifetime')
            digest = hashlib.sha256(body).digest()
        except (ValueError, TypeError, UnicodeError, IndexError):
            raise ValueError('invalid grant') from None
        with self.lock:
            self.used = {key: deadline for key, deadline in self.used.items() if deadline > now}
            self.tickets = {key: value for key, value in self.tickets.items() if value[2] > now}
            if digest in self.used:
                raise ValueError('grant already used')
            self.used[digest] = expires
            ticket = object()
            self.tickets[ticket] = (account, session, expires, hashlib.sha256(grant.encode('ascii')).digest())
            return ticket

    def consume(self, ticket, account, session, grant):
        try:
            session = str(uuid.UUID(session))
        except (TypeError, ValueError, AttributeError):
            raise ValueError('invalid ticket') from None
        try:
            digest = hashlib.sha256(grant.encode('ascii')).digest()
        except (ValueError, TypeError, AttributeError, IndexError, UnicodeError):
            raise ValueError('invalid ticket') from None
        with self.lock:
            try:
                bound = self.tickets.pop(ticket, None)
            except TypeError:
                bound = None
            if bound is None or bound[:2] != (account, session) or type(account) is not int or self.clock() >= bound[2] or not hmac.compare_digest(digest, bound[3]):
                raise ValueError('invalid ticket')
            return bound[2]

    def discard(self, ticket):
        """Discard an unused ticket without allowing the original grant to replay."""
        with self.lock:
            self.tickets.pop(ticket, None)


class SharedGrantAuthority(GrantAuthority):
    """Local ticket binding plus a remote atomic one-use admission check."""
    def __init__(self, secret, api, clock=time.time):
        super().__init__(secret, clock)
        self.api = api

    def issue(self, account, session, grant, **media):
        ticket = super().issue(account, session, grant)
        try:
            result = self.api.consume_grant(account, session, grant, **media)
            if not isinstance(result, dict) or result.get('accepted') is not True:
                raise ValueError('grant admission not confirmed')
        except BaseException:
            with self.lock:
                self.tickets.pop(ticket, None)
            raise
        return ticket
