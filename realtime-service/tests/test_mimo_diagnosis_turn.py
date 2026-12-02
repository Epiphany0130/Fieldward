import base64
import json
import unittest

from mimo_diagnosis_turn import MimoDiagnosisTurn
from mimo_turn import TurnError
from test_mimo_turn import output_wav


class DiagnosisTurnTest(unittest.TestCase):
    def test_uninformative_answer_can_have_no_evidence(self):
        calls = []
        def post(body, *_):
            calls.append(body)
            if len(calls) == 1:
                return {'choices': [{'message': {'content': json.dumps({'question': 'Could you elaborate?', 'evidence': []})}}]}
            return {'choices': [{'message': {'audio': {'data': base64.b64encode(output_wav()).decode()}}}]}
        result = MimoDiagnosisTurn(post, test_only=True).run(b'\0\0', 'Question?')
        self.assertEqual(result.evidence, [])
        self.assertIn('empty', str(calls[0]['messages'][0]['content']).lower())

    def test_structured_evidence_is_not_spoken(self):
        calls = []
        def post(body, *_):
            calls.append(body)
            if len(calls) == 1:
                return {'choices': [{'message': {'content': json.dumps({'question': 'What did you change?', 'evidence': ['Used a cache']})}}]}
            return {'choices': [{'message': {'audio': {'data': base64.b64encode(output_wav()).decode()}}}]}
        result = MimoDiagnosisTurn(post, test_only=True).run(b'\0\0', 'Tell me about the project')
        self.assertEqual(result.evidence, ['Used a cache'])
        self.assertEqual(result.question, 'What did you change?')
        self.assertEqual(calls[0].get('response_format'), {'type': 'json_object'})
        self.assertEqual(calls[0].get('thinking'), {'type': 'disabled'})
        self.assertIn('简体中文', calls[0]['messages'][0]['content'][1]['text'])
        self.assertNotIn('response_format', calls[1])
        self.assertEqual(calls[1]['messages'][0]['content'], result.question)
        self.assertNotIn('Used a cache', repr(result))

    def test_rejects_bad_schema_before_tts(self):
        for payload in ({'question': 'Q?', 'evidence': ['x' * 501]}, {'question': 'Q?', 'evidence': ['x'], 'transcript': 'private'}, {'question': 'x' * 301, 'evidence': ['x']}):
            calls = []
            def post(*_):
                calls.append(1)
                return {'choices': [{'message': {'content': json.dumps(payload)}}]}
            with self.assertRaises(TurnError):
                MimoDiagnosisTurn(post, test_only=True).run(b'\0\0', 'Q?')
            self.assertEqual(len(calls), 1)

    def test_requires_explicit_test_opt_in(self):
        with self.assertRaises(ValueError): MimoDiagnosisTurn(lambda *args: None)
