import json
import unittest

from mimo_diagnosis_planner import MimoDiagnosisPlanner


class FakeHttp:
    def __init__(self, responses):
        self.responses, self.requests = list(responses), []
    def __call__(self, body, timeout, cancelled):
        self.requests.append(body)
        return {'choices': [{'message': {'content': json.dumps(self.responses.pop(0), ensure_ascii=False)}}]}


class PlannerTest(unittest.TestCase):
    def setUp(self):
        self.plan = {'modules': ['java', 'db'], 'question': '请介绍一个 Java 项目？'}
        self.report = {'summary': 'Java 待核验', 'findings': [
            {'capabilityId': 'java', 'outcome': 'NEEDS_PRACTICE', 'highlight': '未说明实现', 'evidence': [0]}]}
        self.http = FakeHttp([self.plan, self.report])
        self.provider = MimoDiagnosisPlanner(self.http, test_only=True)

    def test_plan_and_report_use_bounded_context_and_keypoints(self):
        self.assertEqual(self.provider.plan('backend', '合成简历', ['java', 'db']), self.plan)
        self.provider.observe(['未说明实现'])
        report = self.provider.finish(['java', 'db'])
        self.assertEqual(report['findings'], [{'capabilityId': 'java', 'outcome': 'PENDING', 'highlight': 'AI 关联要点（待核验）：第1轮：未说明实现'},
                                             {'capabilityId': 'db', 'outcome': 'PENDING', 'highlight': '证据不足，待核验'}])
        self.assertEqual(self.provider.finish(['java', 'db']), report)
        self.assertEqual(len(self.http.requests), 2)
        self.assertIn('合成简历', str(self.http.requests[0]))
        self.assertIn('未说明实现', str(self.http.requests[1]))
        self.assertIn('transcript', str(self.http.requests[1]).lower())
        self.provider.clear()
        with self.assertRaises(ValueError): self.provider.finish(['java', 'db'])

    def test_invalid_evidence_and_responses_fail_closed(self):
        self.provider.plan('backend', '合成简历', ['java', 'db'])
        with self.assertRaises(ValueError): self.provider.observe(['x' * 501])
        self.provider.observe(['合成证据'])
        self.http.responses[0]['findings'][0]['evidence'] = [7]
        with self.assertRaises(ValueError): self.provider.finish(['java', 'db'])

    def test_single_use_and_opt_in(self):
        with self.assertRaises(ValueError): MimoDiagnosisPlanner(self.http)
        self.provider.plan('backend', '合成简历', ['java', 'db'])
        with self.assertRaises(ValueError): self.provider.plan('backend', 'other', ['java'])
        with self.assertRaises(ValueError): self.provider.finish(['java'])
        self.provider.clear()
        with self.assertRaises(ValueError): self.provider.plan('backend', 'other', ['java'])

    def test_empty_evidence_cannot_produce_assessment(self):
        self.provider.plan('backend', '合成简历', ['java', 'db'])
        report = self.provider.finish(['java', 'db'])
        self.assertEqual([f['outcome'] for f in report['findings']], ['PENDING', 'PENDING'])
        self.assertEqual(len(self.http.requests), 1)
        self.assertEqual(self.provider.finish(['java', 'db']), report)

    def test_memory_limit(self):
        self.provider.plan('backend', '合成简历', ['java', 'db'])
        for _ in range(10): self.provider.observe(['point'] * 4)
        with self.assertRaises(ValueError): self.provider.observe(['overflow'])

    def test_only_the_first_question_opens_the_conversation(self):
        http = FakeHttp([{'modules': ['cache'], 'question': '缓存更新后库存有偏差。你是如何定位的？最后怎么修复？'}])
        plan = MimoDiagnosisPlanner(http, test_only=True).plan('backend', '虚构缓存项目', ['cache'])
        self.assertEqual(plan['question'], '缓存更新后库存有偏差。你是如何定位的？')

    def test_first_interview_asks_about_a_shortlist_not_every_resume_skill(self):
        route = ['spring-web', 'sql', 'io', 'threads', 'collections']
        broad = {'modules': route, 'question': '请逐项解释所有技术？'}
        http = FakeHttp([broad])
        with self.assertRaisesRegex(ValueError, 'invalid plan'):
            MimoDiagnosisPlanner(http, test_only=True).plan('backend', 'Spring Boot 项目', route)
        good = {'modules': ['spring-web', 'sql'], 'question': '项目中最慢的接口是怎么定位的？'}
        http = FakeHttp([good])
        self.assertEqual(MimoDiagnosisPlanner(http, test_only=True).plan('backend', 'Spring Boot 项目', route), good)
        instructions = http.requests[0]['messages'][0]['content']
        self.assertIn('简体中文', instructions)
        self.assertIn('项目', instructions)

if __name__ == '__main__': unittest.main()

class SafetyTest(unittest.TestCase):
    def test_untrusted_assessment_is_pending_and_contact_is_removed(self):
        http = FakeHttp([{'modules': ['java'], 'question': '项目？'},
                         {'summary': '合成', 'findings': [{'capabilityId': 'java', 'outcome': 'PASSED',
                           'highlight': '精通', 'evidence': [0]}]}])
        p = MimoDiagnosisPlanner(http, test_only=True)
        p.plan_context('backend', '项目经历 联系 test@example.com 电话 13812345678',
                       [{'capabilityId': 'java', 'title': 'Java', 'objective': '理解基础'}])
        self.assertNotIn('test@example.com', str(http.requests[0]))
        self.assertNotIn('13812345678', str(http.requests[0]))
        self.assertIn('理解基础', str(http.requests[0]))
        p.observe(['无关内容'])
        self.assertEqual(p.finish(['java'])['findings'][0]['outcome'], 'PENDING')

class CleanupTest(unittest.TestCase):
    def test_clear_during_http_discards_late_result(self):
        import threading
        entered, release = threading.Event(), threading.Event()
        def post(body, timeout, cancelled):
            entered.set(); release.wait(2)
            return {'choices': [{'message': {'content': '{"modules":["java"],"question":"Q?"}'}}]}
        provider = MimoDiagnosisPlanner(post, test_only=True)
        errors = []
        def run():
            try: provider.plan('backend', 'synthetic', ['java'])
            except Exception as exc: errors.append(exc)
        thread = threading.Thread(target=run); thread.start()
        self.assertTrue(entered.wait(1))
        provider.clear(); release.set(); thread.join(2)
        self.assertFalse(thread.is_alive())
        self.assertTrue(errors)
        self.assertEqual(provider.state, 'closed')
        self.assertFalse(hasattr(provider, 'modules'))
        self.assertEqual(provider.points, [])

    def test_session_clears_provider_when_planning_fails(self):
        from diagnosis_session import DiagnosisSession
        from fake_provider import FakeProvider
        from test_diagnosis_session import Api, grant
        import uuid
        provider = MimoDiagnosisPlanner(lambda *args: (_ for _ in ()).throw(OSError('offline')), test_only=True)
        session = str(uuid.uuid4()); secret = b'x' * 32
        service = DiagnosisSession(secret, Api(), FakeProvider(), provider, lambda *args: None)
        with self.assertRaises(OSError): service.begin(3, session, grant(secret, 3, session), 'PHONE')
        self.assertEqual(provider.state, 'closed')
        self.assertEqual(provider.points, [])

class TraceabilityTest(unittest.TestCase):
    def test_pending_highlight_retains_exact_keypoint_and_labels_it_unverified(self):
        http = FakeHttp([{'modules': ['java'], 'question': 'Q?'}, {'summary': 'invented', 'findings': [
            {'capabilityId': 'java', 'outcome': 'PASSED', 'highlight': 'invented', 'evidence': [0]}]}])
        p = MimoDiagnosisPlanner(http, test_only=True)
        p.plan('backend', 'synthetic', ['java'])
        p.observe(['合成要点：尝试过 Java'])
        finding = p.finish(['java'])['findings'][0]
        self.assertEqual(finding['outcome'], 'PENDING')
        self.assertIn('合成要点：尝试过 Java', finding['highlight'])
        self.assertIn('待核验', finding['highlight'])
        self.assertNotIn('invented', finding['highlight'])

class CitedReportTest(unittest.TestCase):
    def test_distinct_rounds_remain_traceable_without_accepting_model_skill_claims(self):
        http = FakeHttp([{'modules':['sql'], 'question':'练习？'}, {'summary':'精通', 'findings':[
            {'capabilityId':'sql','outcome':'PASSED','highlight':'精通','evidence':[1,0]}]}])
        planner = MimoDiagnosisPlanner(http, test_only=True)
        planner.plan('java','虚构项目',['sql'])
        planner.observe(['使用联合索引'])
        planner.observe(['检查执行计划'])
        report = planner.finish(['sql'])
        self.assertIn('第2轮',report['findings'][0]['highlight'])
        self.assertIn('第1轮',report['findings'][0]['highlight'])
        self.assertIn('检查执行计划',report['findings'][0]['highlight'])
        self.assertIn('使用联合索引',report['findings'][0]['highlight'])
        self.assertEqual(report['findings'][0]['outcome'],'PENDING')
        self.assertNotIn('精通',str(report))
