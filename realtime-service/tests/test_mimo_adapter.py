import base64
import io
import json
import threading
import unittest
import wave

from mimo_adapter import MimoAdapter


def wav(rate=16000, channels=1, width=2):
    out = io.BytesIO()
    with wave.open(out, 'wb') as f:
        f.setparams((channels, width, rate, 0, 'NONE', 'not compressed'))
        f.writeframes(b'\0' * rate * channels * width)
    return out.getvalue()


class MimoAdapterTest(unittest.TestCase):
    def setUp(self):
        self.calls = []
        def post(payload, timeout, cancelled):
            self.calls.append((payload, timeout))
            if payload['model'] == 'mimo-v2.6-pro':
                return {'choices': [{'message': {'content': 'heard'}}]}
            return {'choices': [{'message': {'audio': {'data': base64.b64encode(wav(24000)).decode()}}}]}
        self.adapter = MimoAdapter(post, timeout=5)

    def test_audio_request_and_text(self):
        self.assertEqual(self.adapter.understand(wav(), 'Describe'), 'heard')
        body, timeout = self.calls[0]
        self.assertEqual(timeout, 5)
        self.assertEqual(body['model'], 'mimo-v2.6-pro')
        self.assertTrue(body['messages'][0]['content'][0]['input_audio']['data'].startswith('data:audio/wav;base64,'))

    def test_tts_request_and_validated_wav(self):
        self.assertEqual(self.adapter.speak('hello'), wav(24000))
        body, timeout = self.calls[0]
        self.assertEqual(body['messages'], [{'role': 'assistant', 'content': 'hello'}])
        self.assertEqual(body['audio']['format'], 'wav')
        self.assertEqual(timeout, 5)

    def test_rejects_bad_audio_and_timeout(self):
        for audio in (b'garbage', wav(8000), wav(16000, 2), wav(16000, 1, 1)):
            with self.assertRaises(ValueError): self.adapter.understand(audio, 'test')
        for timeout in (0, -1, float('inf'), True):
            with self.assertRaises(ValueError): MimoAdapter(lambda *_: None, timeout=timeout)
        self.assertFalse(self.calls)

    def test_rejects_wrong_output_format(self):
        adapter = MimoAdapter(lambda *_: {'choices': [{'message': {'audio': {'data': base64.b64encode(wav(16000, 2)).decode()}}}]})
        with self.assertRaises(ValueError): adapter.speak('hello')

    def test_close_cancels_and_clears_usage(self):
        self.adapter.last_usage = {'total_tokens': 1}
        self.adapter.close()
        self.assertIsNone(self.adapter.last_usage)
        with self.assertRaises(InterruptedError): self.adapter.understand(wav(), 'test')
        self.assertFalse(self.calls)

    def test_usage_is_exposed(self):
        adapter = MimoAdapter(lambda *_: {'usage': {'total_tokens': 5}, 'choices': [{'message': {'content': 'ok'}}]})
        self.assertEqual(adapter.understand(wav(), 'test'), 'ok')
        self.assertEqual(adapter.last_usage, {'total_tokens': 5})
        self.assertEqual(adapter.understand_with_usage(wav(), 'test'), ('ok', {'total_tokens': 5}))

    def test_close_during_call_does_not_retain_usage(self):
        entered, release = threading.Event(), threading.Event()
        def post(*_):
            entered.set()
            release.wait(2)
            return {'usage': {'total_tokens': 5}, 'choices': [{'message': {'content': 'ok'}}]}
        adapter = MimoAdapter(post)
        errors = []
        def invoke():
            try: adapter.understand(wav(), 'test')
            except Exception as exc: errors.append(exc)
        thread = threading.Thread(target=invoke)
        thread.start()
        self.assertTrue(entered.wait(2))
        adapter.close()
        release.set()
        thread.join(2)
        self.assertIsNone(adapter.last_usage)
        self.assertIsInstance(errors[0], InterruptedError)

    def test_close_racing_with_usage_assignment_clears_usage(self):
        entered, release = threading.Event(), threading.Event()
        class Response(dict):
            def get(self, key, default=None):
                if key == 'usage':
                    entered.set()
                    release.wait(2)
                return super().get(key, default)
        adapter = MimoAdapter(lambda *_: Response(usage={'total_tokens': 5}, choices=[{'message': {'content': 'ok'}}]))
        worker = threading.Thread(target=lambda: adapter.understand(wav(), 'test'))
        worker.start()
        self.assertTrue(entered.wait(2))
        closer = threading.Thread(target=adapter.close)
        closer.start()
        release.set()
        worker.join(2)
        closer.join(2)
        self.assertIsNone(adapter.last_usage)

    def test_timeout_propagates(self):
        def post(*_): raise TimeoutError()
        with self.assertRaises(TimeoutError): MimoAdapter(post).understand(wav(), 'test')

if __name__ == '__main__': unittest.main()
