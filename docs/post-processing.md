# Transcript post-processing (Wispr-style cleanup)

Hex Mobile includes a post-processing step that runs right after speech recognition and before your NewEra customizations. It cleans raw speech-to-text into what you meant to say: removing verbal fillers, stutters, false starts, and mid-sentence self-corrections, fixing misheard words in context using your synced NewEra vocabulary, and applying natural punctuation and formatting.

## How the pipeline works

1. **Speech recognition** produces the raw transcript (Godseye `transcribe.cpp` or Android on-device recognizer).
2. **Post-processing** cleans the raw transcript:
   - **Server AI cleanup (Godseye, recommended)**: Runs inside the same `POST /transcribe` round-trip when enabled. Uses your configured local LLM (Ollama, `llama-server`, or LM Studio on Godseye) or an HTTPS API provider (Groq, OpenAI, OpenRouter, Google Gemini, or Anthropic).
   - **Built-in rule cleanup (fallback & offline)**: Fast, zero-dependency deterministic cleanup for verbal fillers (`um`, `uh`, `er`, comma-isolated `like`/`you know`/`I mean`), single-word and phrase stutters, spacing, standalone `I`, and sentence capitalization. Runs automatically offline for on-device dictation, when no AI provider is configured, or if the AI provider times out or fails so your words are never lost.
3. **NewEra customizations** run next on the phone (mode corrections, vocabulary aliases, built-in transforms, and custom JS scripts such as `nosa-names` and `inline-insert`).
4. **Transcript history** saves the final text alongside the true raw ASR transcript so **View original** always lets you inspect what the recognizer heard before cleanup and customizations.

## Setting up local AI cleanup on Godseye (recommended, private, free)

Godseye's RTX 4060 (8 GB VRAM) easily fits Parakeet Unified English (~0.73 GB) alongside a fast 3B–4B quantized cleanup model (~2–2.8 GB):

1. Install [Ollama](https://ollama.com/) on Godseye and pull a fast instruction model:
   ```powershell
   ollama pull qwen2.5:3b
   ```
   (Other great local choices: `qwen3:4b`, `llama3.2:3b`, or `gemma3:4b`. Hex sends `think: false` and strips `<think>` blocks automatically for reasoning models.)
2. Restart the updated `hex_server.py` on Godseye.
3. Open **Hex Mobile → Transcript cleanup** on your phone.
   - Hex automatically detects local Ollama models installed on Godseye.
   - Choose **Provider → Ollama (local on Godseye)**, pick your installed model, and tap **Save server AI settings**.
   - Tap **Test cleanup with sample dictation** to preview before/after output and latency.

When you focus a text field on your phone, `POST /prepare` warms both the transcription model and your local Ollama cleanup model in the background so both stay hot in VRAM.

## Using `llama-server`, LM Studio, or a cloud API

In **Hex Mobile → Transcript cleanup**, choose **Provider** to select a preset or enter a custom OpenAI-compatible or Anthropic endpoint:

- **Local OpenAI-compatible**: `llama-server` (`http://127.0.0.1:8080/v1`) or LM Studio (`http://127.0.0.1:1234/v1`).
- **Cloud APIs (HTTPS only)**: Groq (`https://api.groq.com/openai/v1`), OpenAI (`https://api.openai.com/v1`), OpenRouter (`https://openrouter.ai/api/v1`), Google Gemini OpenAI-compat (`https://generativelanguage.googleapis.com/v1beta/openai`), or Anthropic (`https://api.anthropic.com`).

You can also configure defaults on the server via CLI flags or environment variables:

```powershell
.\.venv\Scripts\python.exe hex_server.py --backend vulkan `
  --llm-provider ollama --llm-url http://127.0.0.1:11434 --llm-model qwen2.5:3b
```

Supported env vars: `HEX_LLM_PROVIDER`, `HEX_LLM_URL`, `HEX_LLM_MODEL`, `HEX_LLM_API_KEY`.

## Cleanup styles

- **Light**: Removes fillers and stutters, fixes obvious ASR typos and punctuation, and keeps your phrasing intact.
- **Natural** (default): Wispr-style cleanup — resolves false starts and self-corrections, fixes misheard words using your vocabulary, cleans formatting/lists/numbers, and keeps your natural voice.
- **Polished**: Also smooths awkward spoken grammar into crisp prose without adding facts.

## Unified single-server mode (`provider: "bundled"`, recommended — no Ollama needed)

You can run **Cohere Transcribe + our fine-tuned `hex-cleanup-qwen` model** inside one self-contained `hex_server.py` lifecycle with zero Ollama setup on any Windows or Linux GPU machine:

- **Windows (PowerShell):**
  ```powershell
  .\scripts\setup-unified-server.ps1 -AsrModel cohere_transcribe_2 -CleanupModel hex-cleanup-qwen
  .\scripts\start-server.ps1
  ```
- **Linux:**
  ```bash
  ./scripts/setup-unified-server.sh cohere_transcribe_2 hex-cleanup-qwen
  ```

`hex_server.py` automatically starts, warms, and cleanly shuts down a private loopback Vulkan/CUDA `llama-server` worker backed by `server/models/cleanup/qwen3-1.7b-v2/Qwen3-1.7B.Q4_K_M.gguf` (from Hugging Face `Nosabecom/hex-cleanup-v2-gguf`), sharing the exact same compact wire format (`<style>`, `<vocab>`, `<instruction>`, `<before>`/`<after>`, `<transcript>`). See [`training/README.md`](../training/README.md) and [`training/NEXT_FINETUNE.md`](../training/NEXT_FINETUNE.md).

## Custom fine-tuned model in Ollama (`hex-cleanup`, alternative)

You can fine-tune a dedicated tiny Qwen model (`Qwen3-1.7B` or `Qwen3-0.6B`) on Google Colab with Unsloth + LoRA, quantize it to GGUF, and load it into Ollama as `hex-cleanup`:

```powershell
ollama create hex-cleanup -f Modelfile
```

Any Ollama model whose name starts with `hex-cleanup` automatically appears at the top of **Hex Mobile → Transcript cleanup** and switches `server/postprocess.py` to the compact fine-tuned prompt format (`<style>`, `<vocab>` with phonetic aliases, `<instruction>`, `<before>`/`<after>`, `<transcript>`). See [`training/README.md`](../training/README.md) and [`training/hex_cleanup_colab.ipynb`](../training/hex_cleanup_colab.ipynb).

## Privacy & safety guardrails

- **Bounded cursor context only (opt-out available)**: When **Match surrounding sentence** is enabled, up to 120 characters before and after your cursor are sent alongside the dictated transcript and relevant synced NewEra vocabulary terms so mid-sentence insertions match casing and punctuation. Password fields are never read, and turning **Match surrounding sentence** off stops sending surrounding text completely.
- **Offline phone recognition stays offline**: When **On this phone · offline** is enabled, Hex only runs the local on-phone rule cleaner and never makes network requests.
- **Anti-assistant guardrails**: The raw transcript is isolated inside `<transcript>` tags with explicit non-assistant instructions, output length guardrails, and empty-output protection so questions you dictate are cleaned, never answered.
- **API keys stay private**: Server post-processing settings are stored in `.postprocess.json` (`0600` on POSIX), API keys are never echoed back by `GET /postprocess`, plain HTTP is restricted to loopback hosts only, and HTTP redirects are disabled.
- **Optional fine-tuning logs (off by default)**: By default the server does not persist transcripts. If you opt in with `--corpus-log` (or `HEX_CORPUS_LOG=1`) on the server and toggle **Log transcripts & edits for fine-tuning** on Android (or `-SyncHistory` / `install-newera-corrections.ps1` on NewEra), Hex logs raw ASR text, cleanup output, guardrail-rejected model output, and post-dictation user edits to private `server/logs/events-YYYY-MM.jsonl` files for future fine-tunes. Password fields are never logged.
- **Never loses speech**: If the AI backend is offline, returns an error, fails guardrails, or exceeds its timeout (default 12 s), Hex falls back immediately to rule-based cleanup and delivers your words.
