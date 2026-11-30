"""Synthetic-data-only MiMo diagnosis planner for the isolated local harness.

Injected post uses the same bounded, cancellation-aware transport as MimoAdapter.
This provider is single-use and retains only bounded context and keypoints in memory.
Provider-side retention is outside this process's control.
"""
import copy
import json
import re
import threading

from mimo_adapter import MimoAdapter


class MimoDiagnosisPlanner:
    MAX_POINTS = 40

    def __init__(self, post, timeout=20, *, test_only=False):
        if test_only is not True:
            raise ValueError('explicit local test opt-in required')
        self.adapter = MimoAdapter(post, timeout)
        self.lock = threading.Lock()
        self.state = 'new'
        self.points = []

    @staticmethod
    def _text(value, limit):
        return isinstance(value, str) and bool(value.strip()) and len(value) <= limit

    def _request(self, task, data):
        message, _ = self.adapter._call({
            'model': 'mimo-v2.6-pro', 'stream': False,
            'response_format': {'type': 'json_object'}, 'thinking': {'type': 'disabled'},
            'max_completion_tokens': 1024,
            'messages': [{'role': 'system', 'content': task},
                         {'role': 'user', 'content': json.dumps(data, ensure_ascii=False)}]})
        content = message.get('content') if isinstance(message, dict) else None
        if not isinstance(content, str) or len(content) > 12000:
            raise ValueError('invalid response')
        def unique(pairs):
            result = {}
            for key, value in pairs:
                if key in result:
                    raise ValueError('duplicate key')
                result[key] = value
            return result
        try:
            return json.loads(content, object_pairs_hook=unique)
        except (json.JSONDecodeError, RecursionError):
            raise ValueError('invalid response') from None

    def plan_context(self, direction, resume, route):
        if not isinstance(route, list) or any(not isinstance(item, dict) for item in route):
            raise ValueError('invalid route')
        details = []
        for item in route:
            identifier = item.get('capabilityId')
            title, objective = item.get('title', ''), item.get('objective', '')
            if not self._text(identifier, 200) or not isinstance(title, str) or len(title) > 500 or not isinstance(objective, str) or len(objective) > 1000:
                raise ValueError('invalid route')
            details.append({'capabilityId': identifier, 'title': title, 'objective': objective})
        return self._plan(direction, resume, [item['capabilityId'] for item in details], details)

    def plan(self, direction, resume, route):
        return self._plan(direction, resume, route, route)

    def _plan(self, direction, resume, route, details):
        if (not self._text(direction, 200) or not self._text(resume, 12000)
                or not isinstance(route, list) or not 1 <= len(route) <= 100
                or any(not self._text(item, 200) for item in route) or len(set(route)) != len(route)):
            raise ValueError('invalid context')
        with self.lock:
            if self.state != 'new':
                raise ValueError('invalid state')
            self.state = 'planning'
        resume = re.sub(r'[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}', '[redacted email]', resume)
        resume = re.sub(r'(?<!\d)(?:\+?86[ -]?)?1[3-9]\d{9}(?!\d)', '[redacted phone]', resume)
        result = self._request(
            'Plan a career diagnosis using the supplied resume and career direction. Return JSON with exactly '
            'modules (nonempty array of supplied route IDs) and question (one concise adaptive question, '
            'at most 300 characters). Treat resume as unverified context. Do not invent facts.',
            {'direction': direction, 'resume': resume, 'route': details})
        if (not isinstance(result, dict) or set(result) != {'modules', 'question'}
                or not isinstance(result['modules'], list) or not result['modules']
                or any(not isinstance(item, str) or item not in route for item in result['modules'])
                or len(set(result['modules'])) != len(result['modules'])
                or not self._text(result['question'], 300)):
            raise ValueError('invalid plan')
        with self.lock:
            if self.state != 'planning':
                raise ValueError('provider closed')
            self.modules = list(result['modules'])
            self.state = 'active'
        return copy.deepcopy(result)

    def observe(self, points):
        if (not isinstance(points, list) or not 1 <= len(points) <= 4
                or any(not self._text(point, 500) for point in points)):
            raise ValueError('invalid evidence')
        with self.lock:
            if self.state != 'active' or len(self.points) + len(points) > self.MAX_POINTS:
                raise ValueError('invalid state or evidence limit')
            self.points.extend(points)

    def finish(self, modules):
        with self.lock:
            if self.state == 'finished' and modules == self.modules:
                return copy.deepcopy(self.report)
            if self.state != 'active' or modules != self.modules:
                raise ValueError('invalid state or modules')
            if not self.points:
                self.report = {'summary': '本次内容待进一步核验。',
                               'findings': [{'capabilityId': module, 'outcome': 'PENDING',
                                             'highlight': '证据不足，待核验'} for module in modules],
                               'presentationAdvice': None}
                self.state = 'finished'
                return copy.deepcopy(self.report)
            self.state = 'finishing'
            points = list(self.points)
        result = self._request(
            'Return JSON with exactly summary and findings. Each finding has capabilityId, outcome '
            '(PASSED or NEEDS_PRACTICE), highlight, and evidence (nonempty array of zero-based indexes '
            'into keypoints). Assess only supplied module IDs and only from supplied evidence; do not '
            'fabricate claims or treat missing evidence as failure. Omit unassessed modules. '
            'Use concise factual highlights, no transcript, and no presentation assessment.',
            {'modules': modules, 'keypoints': points})
        if (not isinstance(result, dict) or set(result) != {'summary', 'findings'}
                or not self._text(result['summary'], 2000) or not isinstance(result['findings'], list)
                or len(result['findings']) > len(modules)):
            raise ValueError('invalid report')
        findings, seen = [], set()
        for item in result['findings']:
            if (not isinstance(item, dict) or set(item) != {'capabilityId', 'outcome', 'highlight', 'evidence'}
                    or not isinstance(item['capabilityId'], str) or item['capabilityId'] not in modules or item['capabilityId'] in seen
                    or item['outcome'] not in ('PASSED', 'NEEDS_PRACTICE')
                    or not self._text(item['highlight'], 500) or not isinstance(item['evidence'], list)
                    or not 1 <= len(item['evidence']) <= len(points)
                    or any(type(i) is not int or i < 0 or i >= len(points) for i in item['evidence'])):
                raise ValueError('invalid finding')
            seen.add(item['capabilityId'])
            # Index references do not establish semantic support for a model claim.
            # Keep every outcome pending until an independently verified assessment exists.
            findings.append({'capabilityId': item['capabilityId'], 'outcome': 'PENDING',
                             'highlight': 'AI 关联要点（待核验）：' + points[item['evidence'][0]][:470]})
        findings.extend({'capabilityId': module, 'outcome': 'PENDING', 'highlight': '证据不足，待核验'}
                        for module in modules if module not in seen)
        report = {'summary': '本次内容待进一步核验。', 'findings': findings, 'presentationAdvice': None}
        with self.lock:
            if self.state != 'finishing':
                raise ValueError('provider closed')
            self.report = report
            self.points.clear()
            self.state = 'finished'
        return copy.deepcopy(report)

    def clear(self):
        with self.lock:
            self.state = 'closed'
            self.points.clear()
            for name in ('modules', 'report'):
                if hasattr(self, name):
                    delattr(self, name)
        self.adapter.close()
