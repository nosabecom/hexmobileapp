#!/usr/bin/env bash
# One-command unified Hex Mobile server setup on Linux (Cohere Transcribe + bundled hex-cleanup-qwen, NO Ollama required).
set -euo pipefail

ASR_MODEL="${1:-cohere_transcribe_2}"
CLEANUP_MODEL="${2:-hex-cleanup-qwen}"
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SERVER_DIR="${REPO_ROOT}/server"
NATIVE_DIR="${SERVER_DIR}/native/llama-server"

echo "=== 1. Syncing Python server dependencies (transcribe.cpp) ==="
(cd "${SERVER_DIR}" && uv sync --python 3.12 --frozen)

echo "=== 2. Checking bundled llama-server binary ==="
if [[ ! -x "${NATIVE_DIR}/llama-server" ]] && ! command -v llama-server >/dev/null 2>&1; then
  mkdir -p "${NATIVE_DIR}"
  URL="$(python3 - <<'PY'
import json, urllib.request
req = urllib.request.Request("https://api.github.com/repos/ggml-org/llama.cpp/releases?per_page=15", headers={"User-Agent": "hex-mobile-setup"})
releases = json.loads(urllib.request.urlopen(req, timeout=30).read())
for rel in releases:
    for a in rel.get("assets", []):
        if a["name"].endswith("bin-ubuntu-vulkan-x64.tar.gz") or a["name"].endswith("bin-ubuntu-x64.tar.gz"):
            print(a["browser_download_url"])
            raise SystemExit(0)
PY
)"
  if [[ -z "${URL}" ]]; then
    echo "Could not auto-locate Linux llama-server binary; install llama-server into PATH or ${NATIVE_DIR}/llama-server." >&2
    exit 1
  fi
  echo "Downloading ${URL}..."
  curl -fSL "${URL}" -o "${NATIVE_DIR}/llama.tar.gz"
  tar -xzf "${NATIVE_DIR}/llama.tar.gz" -C "${NATIVE_DIR}"
  rm -f "${NATIVE_DIR}/llama.tar.gz"
  if [[ ! -x "${NATIVE_DIR}/llama-server" ]]; then
    FOUND="$(find "${NATIVE_DIR}" -name llama-server -type f | head -n 1)"
    mv "$(dirname "${FOUND}")"/* "${NATIVE_DIR}/"
  fi
fi

echo "=== 3. Ensuring ASR (${ASR_MODEL}) & bundled cleanup (${CLEANUP_MODEL}) models ==="
PY="${SERVER_DIR}/.venv/bin/python"
"${PY}" - <<PY
import sys, time
sys.path.insert(0, "${SERVER_DIR}")
from model_store import ModelStore
from cleanup_runtime import BundledCleanupRuntime
from postprocess import PostProcessor

ms = ModelStore("${SERVER_DIR}/models", "auto")
m = ms.definition("${ASR_MODEL}")
if not ms.installed(m):
    print("Downloading ASR model ${ASR_MODEL}...")
    ms.download("${ASR_MODEL}")

rt = BundledCleanupRuntime(models_dir="${SERVER_DIR}/models", backend="auto", server_root="${SERVER_DIR}")
if not rt.is_installed("${CLEANUP_MODEL}"):
    print("Downloading bundled cleanup model ${CLEANUP_MODEL}...")
    rt.download_model("${CLEANUP_MODEL}")
    while True:
        st = rt._download_progress.get("${CLEANUP_MODEL}")
        if st is None and rt.is_installed("${CLEANUP_MODEL}"):
            break
        if st and "failed" in st.lower():
            raise SystemExit(st)
        time.sleep(1)

pp = PostProcessor("${SERVER_DIR}/.postprocess.json", models_dir="${SERVER_DIR}/models", backend="auto")
cfg = pp.update({"provider": "bundled", "model": "${CLEANUP_MODEL}", "system_prompt": ""})
print("Unified server ready:", cfg["provider"], cfg["model"], "ai_configured=", cfg["ai_configured"])
PY
