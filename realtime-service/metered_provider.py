"""Experimental provider accounting; request and response content are never stored."""


class MeteredProvider:
    def __init__(self, post, recovery, operation, *, before_call=None):
        self.post, self.recovery, self.operation, self.before_call = post, recovery, operation, before_call

    def __call__(self, body, timeout, cancelled):
        if not isinstance(body, dict):
            raise ValueError('invalid provider request')
        if cancelled.is_set():
            raise InterruptedError('request cancelled')
        if self.before_call is not None:
            self.before_call()
        if cancelled.is_set():
            raise InterruptedError('request cancelled')
        if self.operation is None:
            call = self.recovery.start_anonymous_provider_call(body.get('model'))
        else:
            operation = self.operation() if callable(self.operation) else self.operation
            call = self.recovery.start_provider_call(operation, body.get('model'))
        try:
            response = self.post(body, timeout, cancelled)
            if isinstance(response, dict):
                self.recovery.observe_provider_usage(call, response.get('usage'))
            return response
        finally:
            self.recovery.finish_provider_call()
