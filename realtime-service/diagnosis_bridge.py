"""Provider-independent diagnosis orchestration; no media or transcript persistence.

The caller supplies an authenticated API adapter and a provider. This module does
not implement a network provider or enable the production realtime endpoints.
"""


class DiagnosisBridge:
    def __init__(self, api, provider):
        self.api = api
        self.provider = provider

    def begin(self, account, session, grant):
        context = self.api.context(account, session, grant)
        return self.plan(context)

    def plan(self, context):
        if context.get('purpose') != 'DIAGNOSIS' or not context.get('directionId') or not isinstance(context.get('resume'), str):
            raise ValueError('invalid diagnosis context')
        epoch = context.get('epoch')
        if type(epoch) is not int or epoch < 0:
            raise ValueError('invalid diagnosis epoch')
        route = [item['capabilityId'] for item in context['route']]
        if not route or len(set(route)) != len(route):
            raise ValueError('invalid route')
        plan_context = getattr(self.provider, 'plan_context', None)
        plan = (plan_context(context['directionId'], context['resume'], context['route'])
                if callable(plan_context) else self.provider.plan(context['directionId'], context['resume'], route))
        modules = plan.get('modules')
        if (not isinstance(modules, list) or not modules or len(set(modules)) != len(modules)
                or any(module not in route for module in modules) or not plan.get('question')):
            raise ValueError('invalid diagnosis plan')
        return {'directionId': context['directionId'], 'modules': list(modules), 'question': plan['question'], 'epoch': epoch}

    def complete(self, account, session, grant, event, plan):
        result = self.provider.finish(list(plan['modules']))
        report = self.build_report(plan, result)
        return self.api.report(account, session, grant, event, report, plan['epoch'])

    @staticmethod
    def build_report(plan, result):
        def java_length(value):
            return len(value.encode('utf-16-le', errors='surrogatepass')) // 2

        if not isinstance(result, dict) or not isinstance(result.get('summary'), str) or java_length(result['summary']) > 2000:
            raise ValueError('invalid diagnosis summary')
        advice = result.get('presentationAdvice')
        if advice is not None and (not isinstance(advice, str) or java_length(advice) > 500):
            raise ValueError('invalid presentation advice')
        findings = result.get('findings')
        if not isinstance(findings, list) or len(findings) > 100 or any(
                not isinstance(item, dict) or item.get('capabilityId') not in plan['modules']
                or item.get('outcome') not in ('PASSED', 'NEEDS_PRACTICE', 'PENDING')
                or not isinstance(item.get('highlight'), str) or java_length(item['highlight']) > 500
                for item in findings):
            raise ValueError('invalid diagnosis findings')
        ids = [item['capabilityId'] for item in findings]
        if len(ids) != len(set(ids)):
            raise ValueError('duplicate diagnosis findings')
        return {'directionId': plan['directionId'], 'summary': result['summary'],
                'findings': findings, 'presentationAdvice': result.get('presentationAdvice')}
