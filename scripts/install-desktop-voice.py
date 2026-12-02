"""Fetch pinned local speech and summarization models for Fieldward on Apple Silicon."""
import concurrent.futures
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile
from urllib.request import urlopen

ROOT = Path(__file__).resolve().parents[1] / ".fieldward-runtime" / "models"
MODELS = [
    ("sensevoice", "csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17",
     "2365baeacb507f821a0c8120fcee3d484dba7a07", ["model.int8.onnx", "tokens.txt"]),
    ("summary", "mlx-community/Qwen2.5-1.5B-Instruct-4bit",
     "8b403126fc14f14cfc99bb4cfa72ecbc129ea677",
     ["config.json", "model.safetensors", "model.safetensors.index.json", "tokenizer.json",
      "tokenizer_config.json", "special_tokens_map.json", "merges.txt", "vocab.json", "added_tokens.json"]),
]


def matches(path, entry):
    if not path.is_file() or path.stat().st_size != entry["size"]:
        return False
    lfs = entry.get("lfs")
    digest = hashlib.sha256() if lfs else hashlib.sha1(f"blob {entry['size']}\0".encode())
    with path.open("rb") as reader:
        for block in iter(lambda: reader.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest() == (lfs["sha256"] if lfs else entry["blobId"])


def install(job):
    destination, entry, url = job
    if matches(destination, entry):
        return
    with tempfile.NamedTemporaryFile(dir=destination.parent, delete=False) as temp:
        part = Path(temp.name)
    try:
        subprocess.run(["curl", "--fail", "--location", "--retry", "2", "--silent", "--show-error",
                        "--connect-timeout", "20", "--max-time", "1200", "-o", str(part), url], check=True)
        if not matches(part, entry):
            raise ValueError(f"Model checksum mismatch: {destination.name}")
        part.replace(destination)
    finally:
        part.unlink(missing_ok=True)


if __name__ == "__main__":
    jobs = []
    for directory, repo, revision, names in MODELS:
        with urlopen(f"https://huggingface.co/api/models/{repo}/revision/{revision}?blobs=true", timeout=30) as response:
            metadata = json.load(response)
        if metadata["sha"] != revision:
            raise ValueError("Model revision mismatch")
        files = {item["rfilename"]: item for item in metadata["siblings"]}
        target = ROOT / directory
        target.mkdir(parents=True, exist_ok=True)
        for name in names:
            jobs.append((target / name, files[name], f"https://huggingface.co/{repo}/resolve/{revision}/{name}"))
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
        list(pool.map(install, jobs))
    print("Desktop speech and summary models are ready.")
