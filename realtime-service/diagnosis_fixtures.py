"""Fixed fictional project and locally synthesized speech for the opt-in provider experiment."""
import json
from pathlib import Path
import wave


PROJECT = '虚构练习：用 Spring Boot 实现订单查询与创建接口，练习参数校验和数据库索引。'
MODULES = {'java-backend:java': 'Java 与集合', 'java-backend:api': 'HTTP 与 Spring Boot',
           'sql': '关系数据库与 SQL', 'java-backend:redis': 'Redis 与缓存',
           'java-backend:delivery': 'Git、测试与交付'}


def fixture_context(context):
    """Select only server-owned values. A résumé or edited catalog can never add outbound text."""
    try:
        resume = json.loads(context['resume'])
    except (ValueError, TypeError):
        resume = {}
    if (context.get('directionId') != 'java-backend' or not isinstance(resume, dict)
            or not isinstance(resume.get('experiences'), list)
            or not any(isinstance(p, dict) and p.get('type') == 'PROJECT' and p.get('context') == PROJECT
                       for p in resume['experiences'])):
        raise ValueError('fictional Spring Boot project required')
    route = [{'capabilityId': item['capabilityId'], 'title': MODULES[item['capabilityId']]}
             for item in context['route'] if item.get('capabilityId') in MODULES]
    if not route:
        raise ValueError('fictional Java route required')
    return dict(context, resume=PROJECT, route=route)


def answers_pcm():
    directory = Path(__file__).parent / 'fixtures' / 'diagnosis'
    answers = {}
    for identifier in ('sql-index', 'request-validation'):
        with wave.open(str(directory / (identifier + '.wav')), 'rb') as audio:
            if (audio.getparams()[:3] != (1, 2, 16000) or not 0 < audio.getnframes() <= 160000
                    or audio.getcomptype() != 'NONE'):
                raise ValueError('invalid fixture audio')
            answers[identifier] = audio.readframes(audio.getnframes())
    return answers
