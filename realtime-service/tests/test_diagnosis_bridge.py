import unittest
from diagnosis_bridge import DiagnosisBridge


class FakeApi:
    def __init__(self):
        self.events = []
    def context(self, account, session, grant):
        return {'purpose': 'DIAGNOSIS', 'directionId': 'java', 'resume': 'resume snapshot',
                'epoch': 0, 'route': [{'capabilityId': 'java:core', 'title': 'Core', 'objective': 'Use Java'}]}
    def report(self, account, session, grant, event, report, epoch):
        self.events.append((account, session, grant, event, report))
        return report


class FakeDiagnosis:
    def plan(self, direction, resume, route):
        self.received = (direction, resume, route)
        return {'modules': ['java:core'], 'question': 'Explain Java'}
    def finish(self, modules):
        return {'summary': 'Practice', 'findings': [{'capabilityId': modules[0], 'outcome': 'NEEDS_PRACTICE', 'highlight': 'Needs practice'}], 'presentationAdvice': ''}


class BridgeTest(unittest.TestCase):
    def test_scoped_context_plan_and_report_handoff(self):
        api, provider = FakeApi(), FakeDiagnosis()
        bridge = DiagnosisBridge(api, provider)
        plan = bridge.begin(3, 'session', 'grant')
        self.assertEqual(plan['question'], 'Explain Java')
        self.assertEqual(provider.received, ('java', 'resume snapshot', ['java:core']))
        report = bridge.complete(3, 'session', 'completion-grant', 'event', plan)
        self.assertEqual(report['directionId'], 'java')
        self.assertEqual(api.events[0][:4], (3, 'session', 'completion-grant', 'event'))

    def test_rejects_modules_outside_route(self):
        api, provider = FakeApi(), FakeDiagnosis()
        provider.plan = lambda *args: {'modules': ['other'], 'question': 'Question'}
        with self.assertRaises(ValueError):
            DiagnosisBridge(api, provider).begin(3, 'session', 'grant')

    def test_report_rejects_unplanned_or_duplicate_findings_before_handoff(self):
        api, provider = FakeApi(), FakeDiagnosis()
        bridge = DiagnosisBridge(api, provider)
        plan = bridge.begin(3, 'session', 'grant')
        for findings in ([{'capabilityId': 'other', 'outcome': 'PASSED', 'highlight': 'x'}],
                         [{'capabilityId': 'java:core', 'outcome': 'PASSED', 'highlight': 'x'}] * 2):
            provider.finish = lambda modules: {'summary': 'summary', 'findings': findings}
            with self.assertRaises(ValueError):
                bridge.complete(3, 'session', 'grant', 'event', plan)
        self.assertEqual(api.events, [])
