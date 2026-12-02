"""Synthetic subprocess probe for the isolated Java HTTP integration test."""
import pathlib
import sys
import uuid
from urllib.error import HTTPError
from urllib.request import Request

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
from java_api import JavaApi

base, owner, session, grant = sys.argv[1:]
api = JavaApi(base, '01234567890123456789012345678901')
try:
    with api.opener(Request(api.base + '/provider-start', method='PUT'), timeout=5):
        raise AssertionError('unexpected success for PUT on a POST endpoint')
except HTTPError as error:
    with error:
        assert error.code == 405
owner = int(owner)
operation = str(uuid.uuid4())
epoch = api.register_diagnosis_operation(owner, session, grant, operation)['epoch']
assert api.provider_start(owner, session, grant)['started'] is True
report = {'directionId': 'java-backend', 'summary': 'Synthetic report', 'findings': [], 'presentationAdvice': None}
first = api.complete_diagnosis(owner, session, grant, 'finish', 'report', report, epoch)
second = api.complete_diagnosis(owner, session, grant, 'finish', 'report', report, epoch)
assert first == second
