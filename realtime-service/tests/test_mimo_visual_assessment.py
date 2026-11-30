import json
import unittest
from mimo_visual_assessment import MimoVisualAssessment

class VisualAssessmentTests(unittest.TestCase):
    def response(self, finish='stop'):
        return {'choices': [{'finish_reason': finish, 'message': {'content': json.dumps({'observations': [], 'uncertain': ['画面不清晰'], 'suggestions': ['检查光线']})}}], 'usage': {'total_tokens': 12}}

    def test_fixed_synthetic_image_and_separate_fields(self):
        calls = []
        def post(body, timeout, cancelled):
            calls.append(body)
            return self.response()
        a = MimoVisualAssessment(post, test_only=True)
        result, usage = a.assess()
        self.assertEqual(result['uncertain'], ['画面不清晰'])
        self.assertEqual(result['suggestions'], ['检查光线'])
        self.assertEqual(usage['total_tokens'], 12)
        self.assertTrue(calls[0]['messages'][0]['content'][0]['image_url']['url'].startswith('data:image/png;base64,'))
        with self.assertRaises(TypeError): a.assess(b'personal media', 'video/mp4')

    def test_fail_closed(self):
        with self.assertRaises(ValueError): MimoVisualAssessment(lambda *a: None)
        for finish in ('length', None):
            a = MimoVisualAssessment(lambda *a: self.response(finish), test_only=True)
            with self.assertRaises(ValueError): a.assess()
        a = MimoVisualAssessment(lambda *a: {'choices': [{'finish_reason': 'stop', 'message': {'content': '{}'}}]}, test_only=True)
        with self.assertRaises(ValueError): a.assess()
        a.close()
        with self.assertRaises(InterruptedError): a.assess()

    def test_close_during_request_prevents_return(self):
        holder = {}
        def post(*args):
            holder['adapter'].close()
            return self.response()
        holder['adapter'] = MimoVisualAssessment(post, test_only=True)
        with self.assertRaises(InterruptedError): holder['adapter'].assess()

    def test_builtin_png_integrity(self):
        import base64, struct, zlib
        data = base64.b64decode(MimoVisualAssessment.IMAGE, validate=True)
        self.assertEqual(data[:8], b'\x89PNG\r\n\x1a\n')
        pos, compressed, dimensions, ended = 8, b'', None, False
        while pos < len(data):
            length = struct.unpack('>I', data[pos:pos+4])[0]
            kind, payload = data[pos+4:pos+8], data[pos+8:pos+8+length]
            crc = struct.unpack('>I', data[pos+8+length:pos+12+length])[0]
            self.assertEqual(zlib.crc32(kind + payload), crc)
            if kind == b'IHDR': dimensions = struct.unpack('>IIBBBBB', payload)
            if kind == b'IDAT': compressed += payload
            pos += 12 + length
            if kind == b'IEND': ended = True; break
        self.assertEqual(pos, len(data))
        self.assertTrue(ended)
        self.assertEqual(dimensions, (1, 1, 8, 2, 0, 0, 0))
        self.assertEqual(len(zlib.decompress(compressed)), 4)
