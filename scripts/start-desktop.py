"""Start the built Fieldward desktop web release. Run from any directory."""
import argparse
import json
import os
from pathlib import Path
import secrets
import shutil
import signal
import socket
import subprocess
import tempfile
import time
from urllib.parse import urlsplit, urlunsplit
from urllib.request import urlopen

ROOT = Path(__file__).resolve().parents[1]
RUNTIME = ROOT / ".fieldward-runtime"


def dotenv(path):
    result = {}
    for line in path.read_text().splitlines():
        if line.lstrip().startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        result[key.strip()] = value.strip()
    return result


def check_free(port):
    with socket.socket() as probe:
        probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            probe.bind(("127.0.0.1", port))
        except OSError:
            raise SystemExit(f"Local port {port} is already in use.")


def ready(url):
    try:
        with urlopen(url, timeout=2) as response:
            return response.status == 200
    except OSError:
        return False


def copy_release(source, target):
    # Spring lazily loads classes from the jar. Keep its inode stable across builds.
    with tempfile.NamedTemporaryFile(dir=target.parent, delete=False) as temporary:
        staging = Path(temporary.name)
    try:
        shutil.copyfile(source, staging)
        staging.replace(target)
    finally:
        staging.unlink(missing_ok=True)
    return target


def restore_tunnel(db, destination, remote_port):
    if db.hostname not in ("127.0.0.1", "localhost") or not db.port:
        return
    try:
        with socket.create_connection(("127.0.0.1", db.port), timeout=3):
            return
    except OSError:
        pass
    if not destination or destination.startswith("-"):
        raise SystemExit("Configure FIELDWARD_SSH_TARGET in the private environment or start the database tunnel.")
    if not 0 < int(remote_port) <= 65535:
        raise ValueError("Invalid remote PostgreSQL port")
    subprocess.run(["ssh", "-fNT", "-o", "ExitOnForwardFailure=yes",
                    "-o", "ServerAliveInterval=45", "-o", "ServerAliveCountMax=3",
                    "-L", f"127.0.0.1:{db.port}:127.0.0.1:{remote_port}", destination], check=True)


def run():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--env-file", type=Path)
    parser.add_argument("--open-browser", action="store_true")
    parser.add_argument("--db-port", type=int)
    parser.add_argument("--connect-db", action="store_true", help="Restore the project's SSH tunnel if it is down")
    parser.add_argument("--api-port", type=int, default=18082)
    parser.add_argument("--web-port", type=int, default=5180)
    parser.add_argument("--voice-port", type=int, default=18188)
    args = parser.parse_args()
    RUNTIME.mkdir(mode=0o700, exist_ok=True)
    settings_file = RUNTIME / "settings.json"
    settings = json.loads(settings_file.read_text()) if settings_file.exists() else {}
    env_file = args.env_file or Path(settings.get("env_file", ROOT / ".env"))
    app = dotenv(env_file)
    db_port = args.db_port or settings.get("db_port")
    if db_port:
        db = urlsplit(app["FIELDWARD_DB_URL"].removeprefix("jdbc:"))
        if db.hostname not in ("localhost","127.0.0.1"): raise ValueError("Expected a local SSH tunnel URL")
        app["FIELDWARD_DB_URL"] = "jdbc:" + urlunsplit(db._replace(netloc=f"127.0.0.1:{db_port}"))
    if args.connect_db:
        db = urlsplit(app["FIELDWARD_DB_URL"].removeprefix("jdbc:"))
        restore_tunnel(db, app.get("FIELDWARD_SSH_TARGET") or settings.get("ssh_target"),
                       app.get("FIELDWARD_SSH_POSTGRES_PORT", 55432))
    if not app.get("MIMO_API_KEY"): raise SystemExit("Missing MIMO_API_KEY in the server environment file")
    jars = sorted((ROOT / "api/target").glob("fieldward-api-*.jar"))
    python = RUNTIME / "venv/bin/python"
    if len(jars)!=1 or not (ROOT/"web/dist/index.html").is_file():
        raise SystemExit("Build the Java API and web distribution before starting.")
    if not python.is_file() or not (RUNTIME/"models/summary/model.safetensors").is_file():
        raise SystemExit("Install the local desktop voice models before starting.")
    credential = RUNTIME / "voice-secret"
    if not credential.exists(): credential.write_text(secrets.token_urlsafe(36))
    credential.chmod(0o600)
    voice_key = credential.read_text().strip()
    base = f"http://127.0.0.1:{args.web_port}"
    for port in (args.api_port, args.web_port, args.voice_port): check_free(port)
    if args.env_file or args.db_port:
        settings_file.write_text(json.dumps({**settings, "env_file": str(env_file.resolve()), "db_port": db_port}))
    image = copy_release(jars[0], RUNTIME / "app.jar")
    children = []
    stopped = False
    def stop(*_):
        nonlocal stopped
        stopped = True
    def start(name, command, cwd, extras):
        with (RUNTIME / f"{name}.log").open("w") as log:
            child = subprocess.Popen(command, cwd=cwd, env=dict(os.environ, **extras),
                                     stdout=log, stderr=log, stdin=subprocess.DEVNULL, start_new_session=True)
        children.append(child)
    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    try:
        start("speech", [str(python), "-u", "realtime-service/desktop_speech.py", "--models", str(RUNTIME/"models"),
              "--port", str(args.voice_port)], ROOT, {"FIELDWARD_VOICE_SECRET": voice_key, "HF_HUB_OFFLINE": "1",
                                                    "TOKENIZERS_PARALLELISM":"false"})
        start("api", [shutil.which("java") or "java","-jar",str(image)], ROOT,
              {**app, "FIELDWARD_API_PORT": str(args.api_port), "FIELDWARD_SECURE_COOKIE":"false",
               "FIELDWARD_VOICE_SECRET":voice_key, "FIELDWARD_VOICE_PORT":str(args.voice_port)})
        start("web", [shutil.which("node") or "node", "node_modules/vite/bin/vite.js","preview",
              "--host","127.0.0.1","--port",str(args.web_port),"--strictPort"],
              ROOT/"web", {"FIELDWARD_API_PORT":str(args.api_port)})
        for _ in range(120):
            if stopped or any(p.poll() is not None for p in children):
                raise RuntimeError(f"Startup stopped. See component logs in {RUNTIME}")
            if ready(base+"/api/health") and ready(base+"/login") and ready(f"http://127.0.0.1:{args.voice_port}/health"):
                break
            time.sleep(1)
        else: raise RuntimeError(f"Startup timed out. See logs in {RUNTIME}")
        print(f"Fieldward is ready: {base}",flush=True)
        if args.open_browser:
            subprocess.run(["/usr/bin/open", base], check=False)
        while not stopped:
            if any(p.poll() is not None for p in children): raise RuntimeError("A Fieldward process exited")
            time.sleep(1)
    finally:
        for child in children:
            if child.poll() is None: os.killpg(child.pid,signal.SIGTERM)
        for child in children:
            try: child.wait(timeout=8)
            except subprocess.TimeoutExpired: os.killpg(child.pid,signal.SIGKILL)


if __name__ == "__main__":
    os.umask(0o077)
    run()
