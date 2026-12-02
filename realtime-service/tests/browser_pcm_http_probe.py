"""Drive the local PCM client in headless Chrome, with synthesized Web Audio."""
import asyncio
import json
import os
from pathlib import Path
import secrets
import shutil
import struct
import sys
import tempfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread
from types import SimpleNamespace

from java_pcm_http_probe import SyntheticPlanner, secret
from java_api import JavaApi
from pcm_recovery_service import LocalPcmDiagnosisService

HERE = Path(__file__).resolve().parent


class ToneTurn:
    def run(self, pcm, prompt):
        samples = [value for value, in struct.iter_unpack('<h', pcm)]
        # Capture can begin before Chrome starts rendering the oscillator.
        active = [index for index, sample in enumerate(samples) if abs(sample) > 512]
        assert active, 'expected a non-silent synthetic tone'
        samples = samples[active[0]:active[-1] + 1]
        assert len(samples) >= 4096
        crossings = sum(a <= 0 < b for a, b in zip(samples, samples[1:]))
        assert 390 < crossings * 16000 / len(samples) < 480
        assert prompt == 'Question?'
        return SimpleNamespace(audio=b'synthetic-audio', evidence=['Synthetic observation'],
                               understanding_usage=None, tts_usage=None)

    def interrupt(self):
        pass


async def run_browser(directory, config):
    loop = asyncio.get_running_loop()
    result = loop.create_future()
    prefix = '/' + secrets.token_urlsafe(24) + '/'

    class Page(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_GET(self):
            assets = {
                prefix: ('text/html', b'<script type="module" src="turn.js"></script>'),
                prefix + 'turn.js': ('text/javascript', (HERE / 'browser_pcm_turn.js').read_bytes()),
                '/pcm-client.js': ('text/javascript', (HERE.parent / 'browser-test/pcm-client.js').read_bytes()),
                prefix + 'config': ('application/json', json.dumps(config).encode()),
            }
            if self.path not in assets:
                return self.send_error(404)
            mime, data = assets[self.path]
            self.send_response(200)
            self.send_header('Content-Type', mime)
            self.send_header('Cache-Control', 'no-store')
            self.end_headers()
            self.wfile.write(data)

        def do_POST(self):
            if self.path != prefix + 'result':
                return self.send_error(404)
            passed = self.rfile.read(min(int(self.headers['Content-Length']), 16)) == b'passed'
            self.send_response(204)
            self.end_headers()
            loop.call_soon_threadsafe(result.set_result, passed)

    chrome = os.environ.get('CHROME_PATH') or shutil.which('google-chrome') or shutil.which('chromium') or '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'
    with ThreadingHTTPServer(('127.0.0.1', 0), Page) as server:
        worker = Thread(target=server.serve_forever, daemon=True)
        worker.start()
        browser = None
        try:
            browser = await asyncio.create_subprocess_exec(
                chrome, '--headless=new', '--no-first-run', '--no-default-browser-check',
                '--disable-background-networking', '--autoplay-policy=no-user-gesture-required',
                '--user-data-dir=' + str(directory / 'chrome'),
                f'http://127.0.0.1:{server.server_port}{prefix}',
                stdout=asyncio.subprocess.DEVNULL, stderr=asyncio.subprocess.DEVNULL)
            assert await asyncio.wait_for(result, 20), 'synthetic browser turn failed'
        finally:
            if browser is not None and browser.returncode is None:
                browser.terminate()
                try:
                    await asyncio.wait_for(browser.wait(), 2)
                except asyncio.TimeoutError:
                    browser.kill()
                    await browser.wait()
            await asyncio.to_thread(server.shutdown)
            worker.join()


async def main():
    base, account, session, grant = sys.argv[1:]
    with tempfile.TemporaryDirectory(prefix='fieldward-browser-probe-') as tmp:
        directory = Path(tmp)
        service = LocalPcmDiagnosisService(secret.encode(), JavaApi(base, secret), ToneTurn,
                                           SyntheticPlanner, str(directory / 'outbox'), test_only=True)
        try:
            server = await service.start()
            await run_browser(directory, dict(port=server.sockets[0].getsockname()[1],
                                              account=int(account), session=session, grant=grant))
            assert service.recovery.db.execute('SELECT count(*) FROM staged').fetchone()[0] == 0
        finally:
            await service.close()


if __name__ == '__main__':
    asyncio.run(main())
