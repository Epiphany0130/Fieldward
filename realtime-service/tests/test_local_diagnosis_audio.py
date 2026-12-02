import io
import struct
import unittest
import wave

from local_diagnosis import fake_post
from mimo_turn import MimoTurnCoordinator


class LocalDiagnosisAudioTest(unittest.TestCase):
    def test_synthetic_turn_plays_a_short_soft_tone(self):
        reply = MimoTurnCoordinator(fake_post).run(b'\x00\x00' * 160, 'Synthetic prompt')
        with wave.open(io.BytesIO(reply.audio)) as audio:
            self.assertEqual((audio.getnchannels(), audio.getsampwidth(), audio.getframerate()), (1, 2, 24000))
            rate = audio.getframerate()
            samples = [s for (s,) in struct.iter_unpack('<h', audio.readframes(audio.getnframes()))]

        peak = max(map(abs, samples))
        self.assertGreater(peak, 1000, 'the confirmation should be audible')
        self.assertLess(peak, 7000, 'the tone should be gentle')
        self.assertTrue(0.1 <= len(samples) / rate <= 0.5)
        window = rate // 200  # first and last five milliseconds
        for edge in (samples[:window], samples[-window:]):
            self.assertLess(max(map(abs, edge)), peak / 4)
        crossings = sum(a <= 0 < b for a, b in zip(samples, samples[1:]))
        self.assertTrue(350 < crossings * rate / len(samples) < 700)
