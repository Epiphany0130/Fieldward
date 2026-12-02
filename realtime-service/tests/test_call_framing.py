import unittest
from local_call_media import call_media


class CallFramingTest(unittest.TestCase):
    def test_video_transports_only_anonymous_categories(self):
        event = dict(type='open', account_id=1, session_id='s', grant='g', mode='VIDEO', lighting='EVEN')
        for framing in ('UNASSESSED', 'FRAMED', 'TILTED', 'EDGE'):
            self.assertEqual(call_media(dict(event, framing=framing)), dict(mode='VIDEO', lighting='EVEN', framing=framing))
        for invalid in [dict(event, framing='UNKNOWN'), dict(event, landmarks=[]), dict(event, mode='PHONE', framing='EDGE')]:
            with self.assertRaises(ValueError):
                call_media(invalid)
