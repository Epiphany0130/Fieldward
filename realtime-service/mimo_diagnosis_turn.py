"""Explicitly test-only structured MiMo diagnosis turn; never production enabled.

Audio and provider output are transient. Provider-side retention is not controlled
here; use synthetic data only. Calls are sequential, so realtime latency is unproven.
"""
import json
import re

from mimo_turn import MimoTurnCoordinator


class MimoDiagnosisTurn(MimoTurnCoordinator):
    structured_reply = True

    def __init__(self, post, timeout=20, *, test_only=False):
        if test_only is not True:
            raise ValueError('explicit local test opt-in required')
        super().__init__(post, timeout)

    def run(self, pcm, prompt):
        if not isinstance(prompt, str) or not prompt.strip() or len(prompt) > 300:
            raise ValueError('invalid question')
        instruction = ('Listen to the answer to the following diagnosis question. Return only a JSON object '
                       'with exactly two keys: question (one concise follow-up question, at most 300 characters) '
                       'and evidence (zero to four short factual keypoints, each at most 500 characters). '
                       'Use an empty evidence array when the answer provides no usable evidence; never invent it. '
                       '只根据刚听到的回答追问其中一个具体细节。若它与上一问主题不同，跟随回答的新主题。'
                       '请引用刚听到的技术细节，问一句不超过五十字的问题。不要复述或补问上一问中的其他主题。'
                       '只记录音频实际提到的要点。追问和回答要点一律使用简洁的简体中文。'
                       'Do not include a transcript. Previous question (context only): ' + prompt)
        return super().run(pcm, instruction)

    def _interpret(self, reply):
        if len(reply) > 3000:
            raise ValueError('invalid structured response')
        def unique(pairs):
            result = {}
            for key, value in pairs:
                if key in result:
                    raise ValueError('duplicate key')
                result[key] = value
            return result
        data = json.loads(reply, object_pairs_hook=unique)
        if not isinstance(data, dict) or set(data) != {'question', 'evidence'}:
            raise ValueError('invalid structured response')
        question, evidence = data['question'], data['evidence']
        if (not isinstance(question, str) or not question.strip() or len(question) > 300
                or not isinstance(evidence, list) or len(evidence) > 4
                or any(not isinstance(point, str) or not point.strip() or len(point) > 500 for point in evidence)):
            raise ValueError('invalid structured response')
        end = re.search(r'？|\?(?=\s|$)', question)
        return (question[:end.end()].strip() if end else question.strip()), evidence
