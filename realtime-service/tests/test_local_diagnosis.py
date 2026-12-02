import subprocess
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory


class LocalDiagnosisCommandTest(unittest.TestCase):
    def test_command_requires_explicit_shared_secret_before_listening(self):
        script = Path(__file__).resolve().parents[1] / 'local_diagnosis.py'
        with TemporaryDirectory() as directory:
            result = subprocess.run([sys.executable, str(script), '--outbox', directory + '/outbox'],
                                    env={}, capture_output=True, text=True, timeout=5)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('FIELDWARD_REALTIME_SECRET', result.stderr)
            self.assertFalse(Path(directory, 'outbox').exists())
