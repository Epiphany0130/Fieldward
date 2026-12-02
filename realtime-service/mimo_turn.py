"""Experimental, isolated one-segment MiMo audio turn; not a realtime session."""
import io
import threading
import time
import wave
from dataclasses import dataclass, field
from mimo_adapter import MimoAdapter


def _usage(value):
    """Keep only known token counters, never arbitrary provider keys or text."""
    if not isinstance(value, dict):
        return None
    counters = {'prompt_tokens', 'completion_tokens', 'total_tokens'}
    detail_fields = {
        'prompt_tokens_details': {'cached_tokens', 'audio_tokens', 'text_tokens'},
        'completion_tokens_details': {'reasoning_tokens', 'audio_tokens', 'text_tokens'},
    }
    result = {key: value[key] for key in counters
              if type(value.get(key)) is int and value[key] >= 0}
    for key, allowed in detail_fields.items():
        details = value.get(key)
        if isinstance(details, dict):
            result[key] = {name: details[name] for name in allowed
                           if type(details.get(name)) is int and details[name] >= 0}
    return result


@dataclass(repr=False, frozen=True)
class TurnResult:
    audio: bytes = field(repr=False)
    understanding_usage: dict | None
    tts_usage: dict | None
    evidence: list = field(default_factory=list, repr=False)
    question: str | None = field(default=None, repr=False)


class TurnError(Exception):
    def __init__(self, stage, understanding_usage=None, tts_usage=None):
        super().__init__('audio turn failed during ' + stage)
        self.stage = stage
        self.understanding_usage = understanding_usage
        self.tts_usage = tts_usage


class MimoTurnCoordinator:
    structured_reply = False
    MAX_PCM_BYTES = 16_000 * 2 * 10  # 10 seconds of 16 kHz mono PCM16

    def __init__(self, post, timeout=20):
        adapter = MimoAdapter(post, timeout)
        adapter.close()
        self._post, self._timeout = post, timeout
        self._lock = threading.Lock()
        self._active = None
        self._interrupted = False

    def interrupt(self):
        with self._lock:
            self._interrupted = True
            if self._active is not None:
                self._active.close()

    def _interpret(self, reply):
        return reply, []

    def run(self, pcm, prompt):
        if not isinstance(pcm, bytes) or not pcm or len(pcm) % 2 or len(pcm) > self.MAX_PCM_BYTES:
            raise ValueError('invalid PCM segment')
        MimoAdapter._text(prompt)
        deadline = time.monotonic() + self._timeout
        adapter = MimoAdapter(self._post, self._timeout)
        with self._lock:
            if self._interrupted:
                adapter.close()
                raise InterruptedError('audio turn interrupted')
            if self._active is not None:
                raise RuntimeError('turn already active')
            self._active = adapter
        understanding_usage = None
        stage = 'understanding'
        try:
            output = io.BytesIO()
            with wave.open(output, 'wb') as wav:
                wav.setparams((1, 2, 16000, 0, 'NONE', 'not compressed'))
                wav.writeframes(pcm)
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError('audio turn deadline exceeded')
            adapter.timeout = remaining
            reply, usage = adapter.understand_with_usage(output.getvalue(), prompt, structured=self.structured_reply)
            understanding_usage = _usage(usage)
            if time.monotonic() >= deadline:
                raise TimeoutError('audio turn deadline exceeded')
            if not reply.strip():
                raise ValueError('empty response')
            reply, evidence = self._interpret(reply)
            stage = 'tts'
            # TTS validates text before its request resets the adapter's usage.
            with adapter.lock:
                adapter.last_usage = None
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError('audio turn deadline exceeded')
            adapter.timeout = remaining
            audio, usage = adapter.speak_with_usage(reply)
            result = TurnResult(audio, understanding_usage, _usage(usage), evidence, reply)
            if time.monotonic() >= deadline:
                raise TimeoutError('audio turn deadline exceeded')
            # Completion and interruption are ordered by the coordinator lock.
            with self._lock:
                if adapter.cancelled.is_set():
                    raise InterruptedError('audio turn interrupted')
                self._active = None
            return result
        except InterruptedError:
            error = InterruptedError('audio turn interrupted')
        except Exception:
            current_usage = _usage(adapter.last_usage)
            error = TurnError(stage, understanding_usage if stage == 'tts' else current_usage,
                              current_usage if stage == 'tts' else None)
        finally:
            adapter.close()
            with self._lock:
                if self._active is adapter:
                    self._active = None
        raise error
