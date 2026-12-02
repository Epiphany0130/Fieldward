"""Experimental turn-based MiMo request builder. Not connected to production.

The injected transport must send JSON to Xiaomi's chat completions endpoint,
apply the supplied timeout, and cooperate with the cancellation event. The caller
owns credentials and must enforce an overall deadline and consent before use.
"""
import base64
import binascii
import io
import math
import threading
import wave


class MimoAdapter:
    MAX_WAV_BYTES = 2 * 1024 * 1024  # bounded short segments, not the API's maximum
    MAX_TEXT = 2000

    def __init__(self, post, timeout=20):
        if not callable(post) or isinstance(timeout, bool) or not isinstance(timeout, (int, float)) or not math.isfinite(timeout) or timeout <= 0 or timeout > 60:
            raise ValueError('invalid transport or timeout')
        self.post, self.timeout = post, timeout
        self.cancelled = threading.Event()
        self.lock = threading.Lock()
        self.last_usage = None

    def close(self):
        with self.lock:
            self.cancelled.set()
            self.last_usage = None

    def _call(self, body):
        with self.lock:
            if self.cancelled.is_set():
                raise InterruptedError('adapter closed')
            self.last_usage = None
        response = self.post(body, self.timeout, self.cancelled)
        with self.lock:
            if self.cancelled.is_set():
                raise InterruptedError('adapter closed')
            if not isinstance(response, dict):
                raise ValueError('invalid response')
            usage = response.get('usage')
            self.last_usage = usage
        try:
            return response['choices'][0]['message'], usage
        except (KeyError, IndexError, TypeError):
            raise ValueError('invalid response') from None

    @staticmethod
    def _validate_wav(data, rate):
        if not isinstance(data, bytes) or not 0 < len(data) <= MimoAdapter.MAX_WAV_BYTES:
            raise ValueError('invalid WAV size')
        try:
            with wave.open(io.BytesIO(data), 'rb') as audio:
                if (audio.getnchannels(), audio.getsampwidth(), audio.getcomptype()) != (1, 2, 'NONE') or (rate is not None and audio.getframerate() != rate) or not 8000 <= audio.getframerate() <= 48000:
                    raise ValueError('unsupported WAV format')
                frames = audio.getnframes()
                if not frames or len(audio.readframes(frames)) != frames * 2:
                    raise ValueError('invalid WAV data')
        except (wave.Error, EOFError):
            raise ValueError('invalid WAV') from None

    @classmethod
    def _text(cls, value):
        if not isinstance(value, str) or not value.strip() or len(value) > cls.MAX_TEXT:
            raise ValueError('invalid text')
        return value

    def understand(self, audio, prompt):
        return self.understand_with_usage(audio, prompt)[0]

    def understand_with_usage(self, audio, prompt, *, structured=False):
        self._validate_wav(audio, 16000)
        self._text(prompt)
        body = {'model': 'mimo-v2.6-pro', 'messages': [{'role': 'user', 'content': [
            {'type': 'input_audio', 'input_audio': {'data': 'data:audio/wav;base64,' + base64.b64encode(audio).decode('ascii')}},
            {'type': 'text', 'text': prompt}]}], 'max_completion_tokens': 1024}
        if structured:
            body.update(response_format={'type': 'json_object'}, thinking={'type': 'disabled'})
        message, usage = self._call(body)
        content = message.get('content')
        if not isinstance(content, str):
            raise ValueError('invalid response')
        return content, usage

    def speak(self, text):
        return self.speak_with_usage(text)[0]

    def speak_with_usage(self, text):
        self._text(text)
        message, usage = self._call({'model': 'mimo-v2.5-tts', 'messages': [{'role': 'assistant', 'content': text}], 'audio': {'format': 'wav', 'voice': 'mimo_default'}, 'stream': False})
        try:
            encoded = message['audio']['data']
            if not isinstance(encoded, str) or len(encoded) > 4 * ((self.MAX_WAV_BYTES + 2) // 3):
                raise ValueError('invalid audio')
            audio = base64.b64decode(encoded, validate=True)
        except (KeyError, TypeError, binascii.Error):
            raise ValueError('invalid audio') from None
        self._validate_wav(audio, None)
        return audio, usage
