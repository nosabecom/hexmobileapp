# Next Fine-Tune Playbook (v3 Wishlist & Lessons Learned)

Everything we want to train into **v3** (and every hard-won lesson from v1 & v2) if we ever run another fine-tune.

## 1. New Behaviors to Train in v3

### A. Spoken Quote Commands (`"quote unquote <phrase>"` → `"<phrase>"`)
When dictating, spoken quote cues (and common ASR mishearings of them) should wrap the **intended word or multi-word phrase** in quotation marks and remove the cue words — inferring the natural phrase boundary from grammar/context:
- **Multi-word phrases (primary case):**
  - `He said it was quote unquote totally fine for now.` → `He said it was "totally fine" for now.`
  - `They called it quotes on quotes a minor setback before canceling the launch.` → `They called it "a minor setback" before canceling the launch.`
  - `It's quote and quote ready for production even though tests are red.` → `It's "ready for production" even though tests are red.`
  - `She was like quote unquote I'll get back to you next week.` → `She was like, "I'll get back to you next week."`
- **Single-word inline:**
  - `It's quote unquote temporary.` → `It's "temporary."`
  - `That's quote on quote fixed for now.` → `That's "fixed" for now.`
- **Explicit open/close:**
  - `She said quote let's ship it Friday unquote.` → `She said "let's ship it Friday."`
  - `Mark it open quote needs review close quote.` → `Mark it "needs review."`
- **Hard negatives (do NOT wrap when literally talking about quotes):**
  - `Put quotation marks around the title.` → `Put quotation marks around the title.`
  - `He sent me a quote for the repair.` → `He sent me a quote for the repair.`

Add ~150 training examples in `training/curate_dataset.py` (mostly multi-word phrases with clear syntactic boundaries!) + 6–8 benchmark cases in `training/eval_benchmark.jsonl`.

### B. Stretch Goal: Parsing Tone (Text Cues vs. Vocal Prosody)
- **What a text-only cleanup model CAN learn in v3 (low cost):**
  - Inferring punctuation/emphasis from lexical tone cues: excited/urgent phrasing (`!`), disbelief (`?!`), trailing thought (`...`), casual vs. formal voice preservation, and sarcastic `"quote unquote"` phrases.
- **What a text-only model CANNOT reliably do:**
  - True vocal tone / sarcasm / emotion (e.g., *"Oh, great job."* said sarcastically vs. sincerely) is lost once ASR turns audio into plain text.
  - **Future architecture if we ever want true vocal tone:** either feed a lightweight `<tone>excited|sarcastic|casual|formal</tone>` hint from a tiny audio-prosody classifier, or experiment with an **audio-native** edge model (like **Gemma 4 E2B**'s native audio encoder!) that hears the waveform directly.

### C. ASR Pause-Induced False Sentence Splits (Fragment Repair)
When the speaker pauses briefly mid-thought (especially right after a conjunction, subordinator, preposition, or incomplete verb phrase like `that`, `if`, `because`, `to`, `for`, `with`, `until`, `when`), ASR often inserts a bogus period + capital letter, splitting one sentence into a broken fragment:
- **Subordinator / connector fragments:**
  - `So I decided that. Instead of just waiting for a better model to come along, we should fine-tune our own.` → `So I decided that instead of just waiting for a better model to come along, we should fine-tune our own.`
  - `I think that. Because the server was already running, it didn't reload.` → `I think that because the server was already running, it didn't reload.`
  - `We need to make sure. That the token is saved safely.` → `We need to make sure that the token is saved safely.`
  - `I wanted to ask if. You're still free tonight.` → `I wanted to ask if you're still free tonight.`
  - `It worked until. We restarted the container.` → `It worked until we restarted the container.`
  - `He told me to. Check the logs before pushing.` → `He told me to check the logs before pushing.`
- **Hard negatives (do NOT merge genuinely complete sentences):**
  - `I finished the build. Instead of shipping tonight, let's test tomorrow.` → Keep as two sentences.

Add ~150 programmatic training pairs in `training/curate_dataset.py` (take real clean multi-clause sentences and inject fake `. <Capital>` breaks right after `that`, `if`, `because`, `to`, `for`, `with`, `until`, `when`, `whether`, `about`, `into`, `from`, `instead of`, etc.) + 6–8 benchmark cases in `training/eval_benchmark.jsonl` (including complete-sentence negatives).

### D. Fix the Remaining 4 v2 Edge-Case Misses
Observed live on Godseye's RTX 4060 (`hex-cleanup-qwen:latest`, `Q4_K_M`, 70/75 raw / 71/75 after fixing the number-compression guardrail):

1. **Literal homophone negative traps (`vocab-08`):**
   - *Failure:* `"I dropped a coin on the floor while walking to the store."` with `Qwen (coin)` in `<vocab>` became `"I dropped a Qwen..."` after `Q4_K_M` quantization (bf16 passed!).
   - *Fix for v3:* Increase hard-negative vocab ratio to **~40% of `vocab_phonetic`** (~150+ diverse literal sentences across `coin`, `cool app`, `jupiter`, `parakeet`, `rust`, `prism`, `red is`, `tail scale`) and test **`Q8_0`** (1.8 GB) alongside `Q4_K_M` (1.1 GB) to measure quantization degradation on subtle negatives.
2. **Phonetic vocab inside long 70–150 word rants (`long-01`):**
   - *Failure:* Inside a 70-word rant, `Qwen 3 1.7B` fixed `"cool app"` → `"Google Colab"` but missed `"coin model"` → `"Qwen model"`.
   - *Fix for v3:* Add ~100 long multi-sentence dictation pairs containing 2–3 phonetic `<vocab>` mishearings scattered across sentences 2–5.
3. **Mid-paragraph multi-sentence self-corrections (`long-02`):**
   - *Failure:* `"It capitalized the first word even though I was right after the word because, you know? Actually no, it was right after the word when."` kept both `"because"` and `"Actually no"` inside a 4-sentence rant.
   - *Fix for v3:* Add ~80 long multi-sentence rants where sentence 2 or 3 explicitly retracts part of the previous sentence (mixing `Actually no,`, `Wait no,`, `Sorry,`, and `No, ...`).
4. **Spoken currency/numbers inside self-corrections (`edge-12`):**
   - *Failure:* `"Wait, did I say fifteen dollars? I meant fifty dollars."` → `"I meant fifty dollars."` instead of `"I meant $50."`.
   - *Fix for v3:* Add ~40 combined self-correction + currency/time/number formatting pairs (`fifteen dollars -> fifty dollars` → `$50`, `two thirty -> three forty five` → `3:45`).

---

## 2. Lessons Learned from v1 & v2 (Don't Repeat These!)

1. **Always audit synthetic teacher output before training:**
   - Our Apache-2.0 `Qwen2.5-14B-Instruct` teacher flipped `raw`/`clean` backwards on ~15% of `vocab_phonetic` rows (turning `"Qwen"` into `"coin"`) and left fillers in some `opener_preservation` rows.
   - `training/curate_dataset.py` filtered 4,698 raw rows down to 2,343 spotless teacher rows + 782 mathematically exact programmatic pairs → jumped accuracy from ~85% to **96.0%**.
2. **Always use `train_on_responses_only` + no-think prefill:**
   - For Qwen 3, prefill `<think>\n\n</think>\n\n` in both training markers and Ollama `Modelfile` / `llama-server --reasoning-budget 0` so zero thinking tokens are generated.
3. **Use `trl >= 1.19` `warmup_steps` (not `warmup_ratio`):**
   - `trl==1.19.0` removed `warmup_ratio` from `SFTConfig`.
4. **Filter out `*-mmproj.gguf` when exporting multimodal bases (e.g. Gemma 4 E2B):**
   - Unsloth exports both the text GGUF and `BF16-mmproj.gguf`; text-only dictation only needs the main GGUF.
5. **Fast Colab workflow (saves hours & compute units):**
   - Reuse the curated base dataset from Hugging Face (`Nosabecom/hex-cleanup-dataset`) and append only new v3 edge-case packs instead of regenerating from scratch!
   - An A100 fine-tunes `Qwen3-1.7B` for 3 epochs in **~4.5 minutes** (~1 compute unit!).
   - Download GGUFs from Colab via `colab ssh --identity ... -- cat ...` (not `colab download`, which buffers multi-GB files in base64 JSON), and always run `colab stop -s <session>` immediately after.
   - Store weights & datasets on Hugging Face (`Nosabecom/hex-cleanup-v2-gguf`, `Nosabecom/hex-cleanup-dataset`) via `hf-xet`, never in git history.
