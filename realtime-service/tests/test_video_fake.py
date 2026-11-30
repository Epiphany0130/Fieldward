import unittest
import uuid

from authorization import GrantAuthority
from test_diagnosis_session import grant
from video_fake import VideoFakeSession


class VideoFakeTest(unittest.TestCase):
    def setUp(self):
        self.now = 100
        self.authority = GrantAuthority(b'x' * 32, clock=lambda: self.now)
        self.session = str(uuid.uuid4())
        self.grant = grant(b'x' * 32, 3, self.session, 150)
        self.video = VideoFakeSession(self.authority, clock=lambda: self.now)

    def begin(self, mode='VIDEO'):
        return self.video.begin(3, self.session, self.grant, mode)

    def test_authorization_and_replay(self):
        with self.assertRaises(ValueError):
            self.video.begin(4, self.session, self.grant, 'VIDEO')
        self.begin()
        with self.assertRaises(ValueError):
            VideoFakeSession(self.authority, clock=lambda: self.now).begin(3, self.session, self.grant, 'VIDEO')

    def test_phone_rejects_frames_and_video_advice_is_separate(self):
        self.assertEqual(self.begin('PHONE'), {'audio': False, 'video': False})
        with self.assertRaises(ValueError):
            self.video.frame(bytes(12), 2, 2)
        self.video.close()

    def test_bounded_rate_and_no_frame_retention(self):
        self.begin()
        frame = bytearray(range(12))
        advice = self.video.frame(frame, 2, 2)
        self.assertEqual(advice, {'presentationAdvice': 'Consider even lighting and a clear camera angle.'})
        self.assertFalse(any(value is frame for value in vars(self.video).values()))
        with self.assertRaises(ValueError):
            self.video.frame(frame, 2, 2)
        self.now += 2
        with self.assertRaises(ValueError):
            self.video.frame(bytes(13), 2, 2)
        with self.assertRaises(ValueError):
            self.video.frame(bytes(12), 0, 2)
        self.assertEqual(self.video.frame(frame, 2, 2), advice)
        with self.assertRaises(ValueError):
            self.video.frame(bytes(101 * 100 * 3), 101, 100)

    def test_close_and_expiry_reject_frames(self):
        self.begin()
        self.now = 150
        with self.assertRaises(ValueError):
            self.video.frame(bytes(12), 2, 2)
        self.assertEqual(self.video.state, 'closed')
        self.video.close()

    def test_cancel_clears_session_state(self):
        self.begin()
        self.video.frame(bytes(3), 1, 1)
        self.video.cancel()
        self.assertEqual(self.video.state, 'closed')
        self.assertFalse(hasattr(self.video, 'deadline'))
        with self.assertRaises(ValueError):
            self.video.frame(bytes(3), 1, 1)

    def test_frame_count_limit(self):
        self.begin()
        for _ in range(10):
            self.video.frame(bytes(3), 1, 1)
            self.now += 2
        with self.assertRaises(ValueError):
            self.video.frame(bytes(3), 1, 1)
        self.assertEqual(self.video.state, 'closed')
