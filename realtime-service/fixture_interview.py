"""Local MiMo interview acceptance with server-owned fictional materials."""
import io
import json
import re
import wave

from diagnosis_fixtures import PROJECT
from mimo_adapter import MimoAdapter


PROJECTS = {'order-service': PROJECT}
TARGETS = {'java-backend': '职业方向：Java 后端开发',
           'backend-job': '具体岗位：后端实习合成岗位，要求 Java and SQL'}
POINTS = {
    'sql-index': ['使用执行计划排查订单列表慢查询', '为用户编号和创建时间建立联合索引'],
    'request-validation': ['在请求对象上为商品编号增加非空校验', '用测试检查无效请求是否返回 HTTP 400'],
}
FOCUS = {'verification': '补充验证方法，说明预期结果和实际观察。',
         'decision': '补充选择这个方案的理由及考虑过的替代方案。',
         'example': '准备一个边界用例，并说明对应的预期结果。'}


def parse(content):
    def unique(pairs):
        result = dict(pairs)
        if len(result) != len(pairs):
            raise ValueError('duplicate key')
        return result
    if not isinstance(content, str) or len(content) > 2500:
        raise ValueError('invalid provider result')
    return json.loads(content, object_pairs_hook=unique)


def question(result, keys):
    if not isinstance(result, dict) or set(result) != keys:
        raise ValueError('invalid question')
    value = result['question']
    if not isinstance(value, str) or not value.strip() or len(value) > 240 or '\x00' in value:
        raise ValueError('invalid question')
    first_end = re.search(r'？|\?(?=\s|$)', value)
    return (value[:first_end.end()] if first_end else value).strip()


class FixtureInterview:
    def __init__(self, post, answers):
        self.adapter = MimoAdapter(post, timeout=25)
        self.answers = answers
        self.topics = []
        self.current = None

    def open(self, project, target):
        if project not in PROJECTS or target not in TARGETS or self.current is not None:
            raise ValueError('unknown interview fixture')
        msg, _ = self.adapter._call({'model': 'mimo-v2.6-pro', 'stream': False,
            'response_format': {'type': 'json_object'}, 'thinking': {'type': 'disabled'},
            'max_completion_tokens': 256, 'messages': [
                {'role': 'system', 'content': '你是面试官。根据给定面试目标、要求和简历中的项目，用简体中文问一个具体的开场问题。'
                 '只返回 JSON 对象，question 是一个不超过 240 字的简短问题。不要添加简历未提供的事实。'},
                {'role': 'user', 'content': TARGETS[target] + '\n简历：' + PROJECTS[project]}]})
        self.current = question(parse(msg.get('content')), {'question'})
        return self.current

    def followup_audio(self, followup):
        if not followup:
            return None
        try:
            return self.adapter.speak(followup)
        except (TimeoutError, ValueError, OSError):
            # The browser can show the validated follow-up when optional playback fails.
            return None

    def answer(self, answer):
        if not self.current or len(self.topics) >= 2 or answer not in POINTS or answer not in self.answers:
            raise ValueError('unknown synthetic answer')
        facts = POINTS[answer]
        instruction = ('你是面试官。听这段回答，围绕实际听到的内容用简体中文追问一个细节，不得编造。'
            '仅返回 JSON，question 为一个不超过 240 字的追问，evidence 为能从这段录音听到的要点编号数组'
            '（从 0 开始；听不清留空），focus 为下一步最值得练习的一项：verification、decision 或 example。'
            '不要输出录音原文。上一题：' + self.current + '。备选要点：' + json.dumps(facts, ensure_ascii=False))
        with io.BytesIO() as buf:
            with wave.open(buf, 'wb') as audio:
                audio.setparams((1, 2, 16000, 0, 'NONE', 'not compressed'))
                audio.writeframes(self.answers[answer])
            content, _ = self.adapter.understand_with_usage(buf.getvalue(), instruction, structured=True)
        result = parse(content)
        followup = question(result, {'question', 'evidence', 'focus'})
        indexes, focus = result['evidence'], result['focus']
        if (not isinstance(indexes, list) or len(indexes) > len(facts)
                or any(type(i) is not int or not 0 <= i < len(facts) for i in indexes)
                or len(set(indexes)) != len(indexes) or not isinstance(focus, str) or focus not in FOCUS):
            raise ValueError('invalid answer evidence')
        highlights = '；'.join(facts[i] for i in indexes) if indexes else '本轮没有可核验的回答要点。'
        self.topics.append({'question': self.current, 'answerHighlights': highlights,
                            'feedback': FOCUS[focus] + ' 复习时想一想：' + followup if indexes else '请用一个具体例子重新作答。'})
        self.current = ('追问：' + followup.removeprefix('追问：')) if len(self.topics) == 1 else ''
        return self.current
