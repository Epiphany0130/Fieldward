"""Loopback-only Java API adapter for local integration tests, not deployment."""
import ipaddress
import json
import math
from urllib.parse import urlencode, urlsplit
from urllib.request import build_opener, HTTPRedirectHandler, ProxyHandler, Request


class _NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class JavaApi:
    def __init__(self, base_url, credential, opener=None, timeout=5):
        parsed = urlsplit(base_url)
        try:
            loopback = ipaddress.ip_address(parsed.hostname or '').is_loopback
        except ValueError:
            loopback = False
        if (parsed.scheme != 'http' or not loopback or parsed.username or parsed.password
                or parsed.path not in ('', '/') or parsed.query or parsed.fragment
                or not isinstance(credential, str) or not credential or not math.isfinite(timeout) or timeout <= 0):
            raise ValueError('invalid local Java API configuration')
        self.base = base_url.rstrip('/') + '/api/internal/realtime'
        self.credential, self.timeout = credential, timeout
        self.opener = opener or build_opener(ProxyHandler({}), _NoRedirect()).open

    def _request(self, path, grant=None, payload=None):
        headers = {'X-Realtime-Service': self.credential, 'Accept': 'application/json'}
        if grant is not None:
            headers['X-Realtime-Grant'] = grant
        body = None
        if payload is not None:
            body = json.dumps(payload, separators=(',', ':')).encode()
            headers['Content-Type'] = 'application/json'
        request = Request(self.base + path, data=body, headers=headers)
        with self.opener(request, timeout=self.timeout) as response:
            raw = response.read(1024 * 1024 + 1)
        if len(raw) > 1024 * 1024:
            raise ValueError('response too large')
        return json.loads(raw)

    def context(self, account, session, grant):
        import uuid
        session = str(uuid.UUID(session))
        return self._request('/' + session + '/context?' + urlencode({'accountId': account}), grant)

    def completion_grant(self, account, session):
        return self._request('/completion-grant', payload={'accountId': account, 'sessionId': session})['token']

    def heartbeat(self, account, session, grant):
        return self._request('/heartbeat', grant, {'accountId': account, 'sessionId': session})

    def provider_start(self, account, session, grant):
        return self._request('/provider-start', grant, {'accountId': account, 'sessionId': session})

    def consume_grant(self, account, session, grant, *, mode=None, lighting=None, framing=None):
        media = {key: value for key, value in (('mode', mode), ('lighting', lighting), ('framing', framing)) if value is not None}
        return self._request('/consume-grant', grant, {'accountId': account, 'sessionId': session, **media})

    def renew_grant(self, account, session, grant):
        return self._request('/renew-grant', grant, {'accountId': account, 'sessionId': session})['token']

    def report(self, account, session, grant, event, report, epoch):
        return self._request('/diagnosis-report', grant, {'accountId': account, 'sessionId': session,
                             'eventId': event, 'report': report, 'epoch': epoch})

    def complete_diagnosis(self, account, session, grant, request, event, report, epoch):
        return self._request('/diagnosis-complete', grant, {'accountId': account, 'sessionId': session,
                             'requestId': request, 'eventId': event, 'report': report, 'epoch': epoch})

    def recover_diagnosis(self, account, session, operation, request, event, report, epoch):
        return self._request('/diagnosis-recover-complete', payload={'accountId': account, 'sessionId': session,
                             'operationId': operation, 'requestId': request, 'eventId': event, 'report': report, 'epoch': epoch})

    def finish_diagnosis(self, account, session, grant, request, epoch):
        return self._request('/diagnosis-finish', grant, {'accountId': account, 'sessionId': session,
                             'requestId': request, 'epoch': epoch})

    def cancel_diagnosis(self, account, session, epoch):
        return self._request('/diagnosis-cancel', None, {'accountId': account, 'sessionId': session,
                             'epoch': epoch})

    def register_diagnosis_operation(self, account, session, grant, operation):
        return self._request('/diagnosis-register', grant, {'accountId': account, 'sessionId': session,
                             'operationId': operation})

    def cancel_diagnosis_operation(self, account, session, operation):
        return self._request('/diagnosis-cancel-operation', payload={'accountId': account, 'sessionId': session,
                             'operationId': operation})
