import unittest

from pcm_segment import PcmSegment


class PcmSegmentTest(unittest.TestCase):
    def test_chunks_form_one_pcm_segment_and_are_released(self):
        segment = PcmSegment('pcm_s16le', 16000, 1)
        segment.append(b'\x01')
        segment.append(b'\x02\x03\x04')
        self.assertEqual(segment.take(), b'\x01\x02\x03\x04')
        self.assertEqual(len(segment), 0)
        with self.assertRaises(ValueError):
            segment.take()

    def test_rejects_encoded_or_wrong_format_and_oversize(self):
        for args in [('audio/webm', 16000, 1), ('pcm_s16le', 48000, 1), ('pcm_s16le', 16000, 2)]:
            with self.assertRaises(ValueError):
                PcmSegment(*args)
        segment = PcmSegment('pcm_s16le', 16000, 1)
        with self.assertRaises(ValueError):
            segment.append(b'\0' * (segment.MAX_BYTES + 1))
        self.assertEqual(len(segment), 0)
        segment.append(b'\0')
        with self.assertRaises(ValueError):
            segment.take()
        self.assertEqual(len(segment), 0)

    def test_clear_discards_interrupted_data(self):
        segment = PcmSegment('pcm_s16le', 16000, 1)
        segment.append(b'\x01\x02')
        segment.clear()
        self.assertEqual(len(segment), 0)
        with self.assertRaises(ValueError):
            segment.take()
