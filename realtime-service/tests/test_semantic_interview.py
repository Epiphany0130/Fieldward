import json
import unittest

from fixture_interview import FixtureInterview


class SemanticInterviewTest(unittest.TestCase):
    def test_questions_and_report_use_only_selected_context_and_answer_evidence(self):
        replies = [
            {'question': '订单项目中，接口的参数校验如何设计？另外，建过什么索引？'},
            {'question': '怎样验证联合索引减少了扫描行数？', 'evidence': [1], 'focus': 'verification'},
            {'question': '可以给出一条边界测试用例吗？', 'evidence': [0], 'focus': 'example'},
        ]
        requests = []
        def post(body, *_):
            requests.append(body)
            return {'choices': [{'message': {'content': json.dumps(replies.pop(0), ensure_ascii=False)}}]}
        interview = FixtureInterview(post, {'sql-index': b'\1\0', 'request-validation': b'\2\0'})
        opening = interview.open('order-service', 'backend-job')
        self.assertEqual(opening, '订单项目中，接口的参数校验如何设计？')
        self.assertIn('SQL', str(requests[0]))
        followup = interview.answer('sql-index')
        self.assertIn('联合索引', followup)
        self.assertEqual(interview.answer('request-validation'), '')
        topics = interview.topics
        self.assertEqual([t['question'] for t in topics], [opening, followup])
        self.assertIn('联合索引', topics[0]['answerHighlights'])
        self.assertIn('非空校验', topics[1]['answerHighlights'])
        self.assertIn('验证', topics[0]['feedback'])
        self.assertNotIn('data:audio', str(topics))

    def test_unavailable_followup_audio_preserves_text_and_final_turn_skips_synthesis(self):
        def post(*_):
            raise TimeoutError('test supplier did not synthesize')
        interview=FixtureInterview(post, {})
        self.assertIsNone(interview.followup_audio('追问：怎样验证？'))
        def no_more_calls(*_):
            self.fail('final turn requires no spoken follow-up')
        self.assertIsNone(FixtureInterview(no_more_calls, {}).followup_audio(''))

    def test_unknown_evidence_or_transcript_field_cannot_enter_the_report(self):
        for invalid in ({'evidence': [2]}, {'evidence': [True]}, {'transcript': '全文'}):
            responses = iter([{'question': '说说订单服务？'},
                              {'question': '如何验证？', 'evidence': [0], 'focus': 'example', **invalid}])
            def post(*_):
                return {'choices': [{'message': {'content': json.dumps(next(responses))}}]}
            interview = FixtureInterview(post, {'sql-index': b'\1\0'})
            interview.open('order-service', 'java-backend')
            with self.assertRaises(ValueError):
                interview.answer('sql-index')
            self.assertEqual(interview.topics, [])

    def test_rejects_arbitrary_context_and_audio_before_any_supplier_call(self):
        def forbidden(*_):
            self.fail('private fixture material reached supplier')
        interview = FixtureInterview(forbidden, {})
        with self.assertRaises(ValueError):
            interview.open('private resume', 'backend-job')
        with self.assertRaises(ValueError):
            interview.answer('arbitrary private recording')
