# Hex Cleanup Fine-Tuning Kit (Google Colab + Unsloth + GGUF)

Fine-tune a tiny, ultra-fast Qwen model (**`Qwen3-1.7B`** recommended, or **`Qwen3-0.6B`**) exclusively for Hex Mobile dictation cleanup—quantized to GGUF and served locally on Godseye via Ollama.

## Why fine-tune instead of using a stock 3B–4B LLM?
- **Never drops sentence openers** (`So`, `Well`, `And`, `Honestly`, `Wait`, `Yo`, `Bro`)
- **Cursor-aware mid-sentence splicing** (`<before>` / `<after>` lowercases mid-sentence starts, keeps proper nouns/`I`/acronyms capitalized, strips stray trailing periods)
- **Dynamic dictionary & phonetic repair** (`<vocab>Qwen (coin, quen); Google Colab (cool app)</vocab>` fixes mishearings in context without needing to retrain when you add new words—and leaves literal homophones like *"I dropped a coin"* untouched)
- **Obeys runtime instructions** (`<instruction>...</instruction>` from Hex Mobile's **Custom cleanup notes**)
- **Fast & tiny:** ~1.1 GB (`Q4_K_M`) / ~1.8 GB (`Q8_0`) on Godseye's RTX 4060, ~150–250 ms latency, tiny prompt overhead

## Files in this folder
- `schema.py` — Shared compact wire format (`<style>`, `<vocab>`, `<instruction>`, `<before>`, `<after>`, `<transcript>`) + strict dataset validator
- `eval_benchmark.jsonl` — 60 hard edge-case tests across 9 categories (openers, cursor splicing, phonetic vocab + negative traps, self-corrections, fillers/stutters, grammar, custom instructions, anti-assistant safety, long rants)
- `generate_dataset.py` — Zero-dependency synthetic dataset generator (supports Gemini, OpenRouter, OpenAI, Groq, Anthropic, or local endpoints; automatically resumes and prevents benchmark leakage)
- `hex_cleanup_colab.ipynb` — Turnkey Google Colab notebook (Unsloth LoRA + `train_on_responses_only` + before/after benchmark + GGUF & Ollama `Modelfile` export)
- `eval_cleanup.py` — Local head-to-head benchmark comparing `hex-cleanup` against stock Ollama/API models on accuracy and latency
- `NEXT_FINETUNE.md` — Wishlist and lessons learned for any future v3 fine-tune (including spoken `"quote unquote"` → `"..."`, remaining v2 edge cases, and Colab/HF tips)

## Quickstart (3 steps)

### Step 1 — Generate the training dataset (or do it inside Colab Cell 4)
Using Gemini's OpenAI-compatible endpoint (or OpenRouter / OpenAI / Anthropic):
```bash
export HEX_GEN_API_KEY="YOUR_API_KEY"
python3 training/generate_dataset.py \
  --base-url https://generativelanguage.googleapis.com/v1beta/openai \
  --model gemini-2.5-flash \
  --count 4000 \
  --output training/data/train.jsonl
```
Optional: pass `--vocab-file server/.desktop-customizations.json` to weave a small sample of your real NewEra vocabulary into some examples alongside diverse synthetic vocabularies.

### Step 2 — Fine-tune & quantize in Google Colab
1. Open `training/hex_cleanup_colab.ipynb` in [Google Colab](https://colab.research.google.com/) with a **T4, L4, or A100 GPU**.
2. Pick `BASE_MODEL` (`unsloth/Qwen3-1.7B` recommended, or `unsloth/Qwen3-0.6B`), `QUANTIZATION` (`q4_k_m` or `both`), and run all cells.
3. Inspect the **BEFORE vs. AFTER** benchmark table in Cell 6 & Cell 8 (~15–35 minutes total).
4. Download the exported `.gguf` and `Modelfile` (or grab them from Google Drive `MyDrive/hex-cleanup/export/`).

### Step 3 — Load into Ollama on Godseye & benchmark
In PowerShell on Godseye (in the folder containing the `.gguf` and `Modelfile`):
```powershell
ollama create hex-cleanup -f Modelfile
```
Then open **Hex Mobile → Transcript cleanup** — **`Hex Cleanup (hex-cleanup:latest)`** will appear at the top of your local models list and automatically use the compact fine-tuned prompt format!

Run a head-to-head comparison against your old model:
```bash
python3 training/eval_cleanup.py --provider ollama --model qwen2.5:3b
python3 training/eval_cleanup.py --provider ollama --model hex-cleanup
```
