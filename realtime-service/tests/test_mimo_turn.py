import base64
import io
import threading
import unittest
import wave
from unittest.mock import patch

import mimo_turn

from mimo_turn import MimoTurnCoordinator, TurnError


def output_wav():
    out = io.BytesIO()
    with wave.open(out, 'wb') as f:
        f.setparams((1, 2, 24000, 0, 'NONE', 'not compressed'))
        f.writeframes(b'\0\0' * 240)
    return out.getvalue()


class TurnTest(unittest.TestCase):
    def test_audio_turn_shares_deadline_between_understanding_and_speech(self):
        clock = [100.0]
        budgets = []
        def post(body, timeout, cancelled):
            budgets.append(timeout)
            if len(budgets) == 1:
                clock[0] += 8
                return {'choices': [{'message': {'content': 'reply'}}]}
            return {'choices': [{'message': {'audio': {'data': base64.b64encode(output_wav()).decode()}}}]}
        with patch('mimo_turn.time.monotonic', side_effect=lambda: clock[0]):
            MimoTurnCoordinator(post, timeout=10).run(b'\0\0', 'prompt')
        self.assertEqual(budgets, [10, 2])

    def test_expired_understanding_does_not_start_speech(self):
        clock = [100.0]
        calls = []
        def post(body, timeout, cancelled):
            calls.append(body)
            clock[0] += 11
            return {'choices': [{'message': {'content': 'reply'}}]}
        with patch('mimo_turn.time.monotonic', side_effect=lambda: clock[0]):
            with self.assertRaises(TurnError):
                MimoTurnCoordinator(post, timeout=10).run(b'\0\0', 'prompt')
        self.assertEqual(len(calls), 1)

    def test_late_speech_is_discarded_and_usage_is_preserved(self):
        clock = [100.0]
        def post(body, timeout, cancelled):
            if body['model'] == 'mimo-v2.6-pro':
                return {'usage': {'total_tokens': 7}, 'choices': [{'message': {'content': 'reply'}}]}
            clock[0] += 11
            return {'usage': {'total_tokens': 3}, 'choices': [{'message': {'audio': {'data': base64.b64encode(output_wav()).decode()}}}]}
        with patch('mimo_turn.time.monotonic', side_effect=lambda: clock[0]):
            with self.assertRaises(TurnError) as ctx:
                MimoTurnCoordinator(post, timeout=10).run(b'\0\0', 'prompt')
        self.assertEqual(ctx.exception.understanding_usage, {'total_tokens': 7})
        self.assertEqual(ctx.exception.tts_usage, {'total_tokens': 3})
    def test_pcm_to_understanding_to_speech_with_usage(self):
        calls = []
        def post(body, timeout, cancelled):
            calls.append(body)
            if len(calls) == 1:
                raw = base64.b64decode(body['messages'][0]['content'][0]['input_audio']['data'].split(',')[1])
                with wave.open(io.BytesIO(raw)) as f:
                    self.assertEqual((f.getframerate(), f.getnchannels(), f.getsampwidth()), (16000, 1, 2))
                    self.assertEqual(f.readframes(f.getnframes()), b'\x01\x02' * 160)
                return {'usage': {'total_tokens': 7}, 'choices': [{'message': {'content': 'synthetic reply'}}]}
            self.assertEqual(body['messages'][0]['content'], 'synthetic reply')
            return {'usage': {'total_tokens': 3}, 'choices': [{'message': {'audio': {'data': base64.b64encode(output_wav()).decode()}}}]}
        coordinator = MimoTurnCoordinator(post)
        result = coordinator.run(b'\x01\x02' * 160, 'Respond briefly')
        self.assertEqual(result.audio, output_wav())
        self.assertEqual((result.understanding_usage, result.tts_usage), ({'total_tokens': 7}, {'total_tokens': 3}))
        self.assertIsNone(coordinator._active)
        self.assertNotIn('synthetic reply', repr(coordinator.__dict__))
        self.assertNotIn('synthetic reply', repr(result))

    def test_bounds_and_empty_reply(self):
        calls = []
        def post(*args):
            calls.append(1)
            return {'choices': [{'message': {'content': ''}}]}
        coordinator = MimoTurnCoordinator(post)
        for pcm in (b'', b'1', b'\0' * (coordinator.MAX_PCM_BYTES + 2), 'bad'):
            with self.assertRaises(ValueError): coordinator.run(pcm, 'prompt')
        self.assertFalse(calls)
        with self.assertRaises(TurnError) as ctx: coordinator.run(b'\0\0', 'prompt')
        self.assertEqual(ctx.exception.stage, 'understanding')
        self.assertEqual(len(calls), 1)
        self.assertIsNone(coordinator._active)

    def test_failure_has_completed_call_usage_and_no_provider_detail(self):
        def post(body, *_):
            if body['model'] == 'mimo-v2.6-pro':
                return {'usage': {'total_tokens': 9}, 'choices': [{'message': {'content': 'synthetic reply'}}]}
            raise ValueError('sensitive provider detail')
        coordinator = MimoTurnCoordinator(post)
        with self.assertRaises(TurnError) as ctx: coordinator.run(b'\0\0', 'prompt')
        self.assertEqual(ctx.exception.stage, 'tts')
        self.assertEqual(ctx.exception.understanding_usage, {'total_tokens': 9})
        self.assertIsNone(ctx.exception.tts_usage)
        self.assertNotIn('sensitive', str(ctx.exception))
        self.assertIsNone(ctx.exception.__context__)
        self.assertIsNone(coordinator._active)

    def test_tts_validation_failure_does_not_repeat_understanding_usage(self):
        calls = []
        def post(*_):
            calls.append(1)
            return {'usage': {'total_tokens': 12},
                    'choices': [{'message': {'content': 'x' * 2001}}]}
        with self.assertRaises(TurnError) as ctx:
            MimoTurnCoordinator(post).run(b'\0\0', 'prompt')
        self.assertEqual(ctx.exception.stage, 'tts')
        self.assertEqual(ctx.exception.understanding_usage, {'total_tokens': 12})
        self.assertIsNone(ctx.exception.tts_usage)
        self.assertEqual(len(calls), 1)

    def test_malformed_understanding_preserves_only_known_usage(self):
        def post(*_):
            return {'usage': {'total_tokens': 12, 'secret_tokens': 99,
                              'prompt_tokens_details': {'audio_tokens': 4, 'private_tokens': 5}},
                    'choices': [{'message': {'content': None}}]}
        coordinator = MimoTurnCoordinator(post)
        with self.assertRaises(TurnError) as ctx:
            coordinator.run(b'\0\0', 'prompt')
        self.assertEqual(ctx.exception.understanding_usage,
                         {'total_tokens': 12, 'prompt_tokens_details': {'audio_tokens': 4}})
        self.assertIsNone(ctx.exception.tts_usage)

    def test_interrupt_after_tts_response_prevents_audio_result(self):
        entered, release = threading.Event(), threading.Event()
        def post(body, *_):
            if body['model'] == 'mimo-v2.6-pro':
                return {'choices': [{'message': {'content': 'reply'}}]}
            return {'usage': {'total_tokens': 1}, 'choices': [{'message': {'audio': {'data': base64.b64encode(output_wav()).decode()}}}]}
        original = mimo_turn._usage
        def blocked_usage(value):
            if value == {'total_tokens': 1}:
                entered.set()
                release.wait(2)
            return original(value)
        coordinator = MimoTurnCoordinator(post)
        results, errors = [], []
        def run():
            try: results.append(coordinator.run(b'\0\0', 'prompt'))
            except Exception as exc: errors.append(exc)
        with patch('mimo_turn._usage', side_effect=blocked_usage):
            worker = threading.Thread(target=run)
            worker.start()
            self.assertTrue(entered.wait(2))
            coordinator.interrupt()
            release.set()
            worker.join(2)
        self.assertFalse(worker.is_alive())
        self.assertFalse(results)
        self.assertIsInstance(errors[0], InterruptedError)

    def test_interrupt_and_single_active_turn(self):
        entered, release = threading.Event(), threading.Event()
        def post(body, timeout, cancelled):
            entered.set()
            release.wait(2)
            return {'usage': {'total_tokens': 1}, 'choices': [{'message': {'content': 'reply'}}]}
        coordinator = MimoTurnCoordinator(post)
        errors = []
        def run():
            try: coordinator.run(b'\0\0', 'prompt')
            except Exception as exc: errors.append(exc)
        thread = threading.Thread(target=run)
        thread.start()
        self.assertTrue(entered.wait(2))
        with self.assertRaises(RuntimeError): coordinator.run(b'\0\0', 'prompt')
        coordinator.interrupt()
        release.set()
        thread.join(2)
        self.assertFalse(thread.is_alive())
        self.assertIsInstance(errors[0], InterruptedError)
        self.assertIsNone(coordinator._active)

if __name__ == '__main__': unittest.main()

class PersistentCancellationTest(unittest.TestCase):
    def test_interrupt_before_run_prevents_provider_call(self):
        calls = []
        coordinator = MimoTurnCoordinator(lambda *args: calls.append(args))
        coordinator.interrupt()
        with self.assertRaises(InterruptedError):
            coordinator.run(b'\0\0', 'prompt')
        self.assertEqual(calls, [])
