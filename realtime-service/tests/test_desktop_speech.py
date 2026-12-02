import unittest

from desktop_speech import answer_points, MAX_PCM_BYTES


class DesktopSpeechTest(unittest.TestCase):
    def test_only_local_summary_is_returned_and_both_models_are_called(self):
        audio = b'\x02\x00' * 16000
        heard = []
        def summarize(text):
            heard.append(text)
            return '["执行计划","确认索引"]'
        self.assertEqual(answer_points(audio, lambda _: '我当时是先用执行计划来确认索引到底生没生效的。', summarize),
                         {'points': '执行计划；确认索引'})
        self.assertEqual(len(heard), 1)

    def test_silence_invalid_pcm_and_unabridged_output_are_never_sent_as_points(self):
        for data in (b'', b'x', bytes(MAX_PCM_BYTES + 2)):
            with self.assertRaises(ValueError):
                answer_points(data, lambda _: self.fail(), lambda _: self.fail())
        for text, summary in [('', '编造的答案'), ('<|zh|><|Speech|>', 'x'),
                              ('我先查看执行计划，再验证索引的选择性。', '我先查看执行计划，再验证索引的选择性。')]:
            with self.assertRaises(ValueError):
                answer_points(b'\x03\x01' * 8000, lambda _: text, lambda _: summary)

    def test_model_cannot_add_an_unreported_performance_gain(self):
        text = '我先检查查询计划，再给两个字段建立联合索引。'
        result = answer_points(b'xx' * 8000, lambda _: text, lambda _: '["建立联合索引","性能提升了百分之九十"]')
        self.assertEqual(result['points'], '建立联合索引')
