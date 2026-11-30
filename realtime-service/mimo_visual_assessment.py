"""Fixed synthetic image experiment, never connected to production or scoring."""
import json
from mimo_adapter import MimoAdapter


class MimoVisualAssessment(MimoAdapter):
    # Fixed, generated 1x1 PNG; callers cannot supply media or audio.
    IMAGE = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4//8/AAX+Av4N70a4AAAAAElFTkSuQmCC'
    PROMPT = ('仅描述画面中可直接观察的环境或镜头构图；不推断人物外貌、身份、情绪、能力或表现。'
              '证据不足写入 uncertain，不要猜测。建议与观察分开，勿打分。'
              '只返回 JSON 对象，包含 observations、uncertain、suggestions 三个字符串数组。')

    def __init__(self, post, timeout=20, *, test_only=False):
        if test_only is not True:
            raise ValueError('test-only opt-in required')
        super().__init__(post, timeout)

    def assess(self):
        body = {'model': 'mimo-v2.6-pro', 'messages': [{'role': 'user', 'content': [
            {'type': 'image_url', 'image_url': {'url': 'data:image/png;base64,' + self.IMAGE}},
            {'type': 'text', 'text': self.PROMPT}]}], 'response_format': {'type': 'json_object'},
            'thinking': {'type': 'disabled'}, 'max_completion_tokens': 512, 'stream': False}
        with self.lock:
            if self.cancelled.is_set():
                raise InterruptedError('adapter closed')
        response = self.post(body, self.timeout, self.cancelled)
        try:
            choice = response['choices'][0]
            if choice['finish_reason'] != 'stop':
                raise ValueError()
            result = json.loads(choice['message']['content'])
            if not isinstance(result, dict) or set(result) != {'observations', 'uncertain', 'suggestions'}:
                raise ValueError()
            for value in result.values():
                if not isinstance(value, list) or len(value) > 10 or any(not isinstance(s, str) or not s.strip() or len(s) > 300 for s in value):
                    raise ValueError()
            usage = response.get('usage')
        except (ValueError, TypeError, KeyError, IndexError):
            raise ValueError('invalid assessment response') from None
        with self.lock:
            if self.cancelled.is_set():
                raise InterruptedError('adapter closed')
            return result, usage
