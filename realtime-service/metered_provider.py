"""Experimental provider accounting; request and response content are never stored."""


class MeteredProvider:
    def __init__(self, post, recovery, operation):
        self.post, self.recovery, self.operation = post, recovery, operation

    def __call__(self, body, timeout, cancelled):
        if not isinstance(body, dict):
            raise ValueError('invalid provider request')
        if cancelled.is_set():
            raise InterruptedError('request cancelled')
        call = self.recovery.start_provider_call(self.operation, body.get('model'))
        try:
            response = self.post(body, timeout, cancelled)
            if isinstance(response, dict):
                self.recovery.observe_provider_usage(call, response.get('usage'))
            return response
        finally:
            self.recovery.finish_provider_call()
