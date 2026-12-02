import importlib.util
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase
from unittest.mock import patch
from urllib.parse import urlsplit


spec = importlib.util.spec_from_file_location(
    "desktop_launcher", Path(__file__).resolve().parents[2] / "scripts/start-desktop.py")
launcher = importlib.util.module_from_spec(spec)
spec.loader.exec_module(launcher)


class DesktopLauncherTests(TestCase):
    def test_cold_start_restores_the_configured_database_tunnel(self):
        address = urlsplit("postgresql://127.0.0.1:25543/fieldward")
        with patch.object(launcher.socket, "create_connection", side_effect=ConnectionRefusedError()), \
                patch.object(launcher.subprocess, "run") as run:
            launcher.restore_tunnel(address, "learner@example.invalid", 5439)
        command = run.call_args.args[0]
        self.assertEqual(command[-2:], ["127.0.0.1:25543:127.0.0.1:5439", "learner@example.invalid"])
        self.assertTrue(run.call_args.kwargs["check"])

    def test_running_tunnel_needs_no_ssh_configuration(self):
        with patch.object(launcher.socket, "create_connection"), patch.object(launcher.subprocess, "run") as run:
            launcher.restore_tunnel(urlsplit("postgresql://localhost:55432/fieldward"), None, 55432)
        run.assert_not_called()

    def test_rebuilding_the_packaged_jar_leaves_the_running_release_intact(self):
        with TemporaryDirectory() as name:
            root = Path(name)
            jar = root / "build.jar"
            jar.write_bytes(b"first release")
            image = launcher.copy_release(jar, root / "app.jar")
            jar.write_bytes(b"second release")
            self.assertEqual(image.read_bytes(), b"first release")
