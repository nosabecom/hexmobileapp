#!/usr/bin/env bash
set -euo pipefail

MODEL="${1:-qwen3-1.7b-v2}"
TAG="${2:-cleanup-model-v2}"
REPO="${3:-nosabecom/hexmobileapp}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEST_DIR="${SCRIPT_DIR}/../server/models/cleanup/${MODEL}"
mkdir -p "${DEST_DIR}"

case "${MODEL}" in
  qwen3-1.7b-v2)
    OLLAMA_NAME="hex-cleanup-qwen"
    ASSETS=("Qwen3-1.7B.Q4_K_M.gguf" "Modelfile.qwen3-1.7b-v2")
    MODELFILE_ASSET="Modelfile.qwen3-1.7b-v2"
    ;;
  gemma3-1b)
    OLLAMA_NAME="hex-cleanup-gemma3"
    ASSETS=("gemma-3-1b-it.Q8_0.gguf" "Modelfile.gemma3-1b")
    MODELFILE_ASSET="Modelfile.gemma3-1b"
    ;;
  gemma4-e2b-v2)
    OLLAMA_NAME="hex-cleanup-gemma4"
    ASSETS=("gemma-4-E2B-it.Q4_K_M.gguf.part00" "gemma-4-E2B-it.Q4_K_M.gguf.part01" "Modelfile.gemma4-e2b-v2")
    MODELFILE_ASSET="Modelfile.gemma4-e2b-v2"
    ;;
  *)
    echo "Usage: $0 [qwen3-1.7b-v2|gemma4-e2b-v2|gemma3-1b]" >&2
    exit 1
    ;;
esac

echo "Downloading ${MODEL} from ${REPO}@${TAG} -> ${DEST_DIR} ..."
for asset in "${ASSETS[@]}"; do
  gh release download "${TAG}" --repo "${REPO}" --pattern "${asset}" --dir "${DEST_DIR}" --clobber
done

if [[ "${MODEL}" == "gemma4-e2b-v2" ]]; then
  echo "Reassembling Gemma 4 E2B GGUF parts..."
  cat "${DEST_DIR}/gemma-4-E2B-it.Q4_K_M.gguf.part00" "${DEST_DIR}/gemma-4-E2B-it.Q4_K_M.gguf.part01" > "${DEST_DIR}/gemma-4-E2B-it.Q4_K_M.gguf"
  rm -f "${DEST_DIR}/gemma-4-E2B-it.Q4_K_M.gguf.part00" "${DEST_DIR}/gemma-4-E2B-it.Q4_K_M.gguf.part01"
fi

cp "${DEST_DIR}/${MODELFILE_ASSET}" "${DEST_DIR}/Modelfile"
echo "Creating Ollama model '${OLLAMA_NAME}'..."
(cd "${DEST_DIR}" && ollama create "${OLLAMA_NAME}" -f Modelfile)
echo "Done! '${OLLAMA_NAME}' is ready in Ollama."
