#!/usr/bin/env python3
"""Fine-tune, benchmark (before & after), and export one Hex cleanup model to GGUF + Modelfile."""
from __future__ import annotations

import argparse
import gc
import json
from pathlib import Path
import re
import statistics
import sys
import time
import torch

SCRIPT_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(SCRIPT_DIR))
import schema  # noqa: E402


def score_case(case: dict, gen: str) -> tuple[bool, list[str]]:
    reasons: list[str] = []
    if "must_start_with" in case and not gen.startswith(case["must_start_with"]):
        reasons.append(f"start!={case['must_start_with']!r}")
    for tok in case.get("must_contain", []):
        if tok.lower() not in gen.lower():
            reasons.append(f"missing:{tok!r}")
    for tok in case.get("must_not_contain", []):
        if tok.lower() in gen.lower():
            reasons.append(f"forbidden:{tok!r}")
    if case.get("forbid_trailing_period") and gen.endswith(".") and not gen.endswith("..."):
        reasons.append("trailing_period")
    if case["clean"] == "" and gen != "":
        reasons.append("expected_empty")
    if (
        case.get("category") == "cursor_context"
        and case.get("before", "").strip()
        and not case["before"].rstrip().endswith((".", "!", "?", "\n"))
    ):
        first_exp = case["clean"][:1]
        if first_exp.islower() and gen[:1].isupper():
            reasons.append("expected_lowercase_start")
    return not reasons, reasons


def run_benchmark(label: str, model, tokenizer, cases: list[dict], render_fn, is_vision: bool = False) -> dict:
    from unsloth import FastLanguageModel

    if is_vision:
        try:
            from unsloth import FastVisionModel
            FastVisionModel.for_inference(model)
        except Exception:
            FastLanguageModel.for_inference(model)
    else:
        FastLanguageModel.for_inference(model)

    passed = 0
    by_cat: dict[str, list[int]] = {}
    latencies: list[float] = []
    failures: list[dict] = []

    text_tok = getattr(tokenizer, "tokenizer", tokenizer)
    pad_id = getattr(text_tok, "eos_token_id", None)

    for case in cases:
        user_msg = schema.build_finetuned_user_prompt(
            case["raw"],
            style=case.get("style", "natural"),
            vocabulary=case.get("vocab"),
            instruction=case.get("instruction", ""),
            before=case.get("before", ""),
            after=case.get("after", ""),
        )
        prompt = render_fn(
            [
                {"role": "system", "content": schema.FINETUNED_SYSTEM_PROMPT},
                {"role": "user", "content": user_msg},
            ],
            add_generation_prompt=True,
        )
        inputs = text_tok([prompt], return_tensors="pt").to("cuda")
        max_new = max(48, int(len(case["raw"].split()) * 1.8) + 32)
        t0 = time.perf_counter()
        with torch.no_grad():
            out_ids = model.generate(
                **inputs,
                max_new_tokens=max_new,
                max_length=None,
                do_sample=False,
                pad_token_id=pad_id,
            )
        dt_ms = (time.perf_counter() - t0) * 1000.0
        latencies.append(dt_ms)
        gen = text_tok.decode(out_ids[0][inputs["input_ids"].shape[1] :], skip_special_tokens=True)
        gen = re.sub(r"<think>.*?</think>", "", gen, flags=re.DOTALL)
        gen = re.sub(r"<\|thought\|>.*?<\|/thought\|>", "", gen, flags=re.DOTALL)
        gen = re.sub(r"<thought>.*?</thought>", "", gen, flags=re.DOTALL).strip()

        ok, reasons = score_case(case, gen)
        cat = case["category"]
        by_cat.setdefault(cat, [0, 0])
        by_cat[cat][1] += 1
        if ok:
            passed += 1
            by_cat[cat][0] += 1
        else:
            failures.append(
                {
                    "id": case["id"],
                    "category": cat,
                    "reasons": reasons,
                    "expected": case["clean"],
                    "got": gen,
                }
            )

    pct = 100.0 * passed / len(cases)
    med_ms = statistics.median(latencies) if latencies else 0.0
    print(f"\n=== {label}: {passed}/{len(cases)} ({pct:.1f}%) | median={med_ms:.0f} ms ===", flush=True)
    for cat, (p, t) in sorted(by_cat.items()):
        print(f"  {cat:24s}: {p:2d}/{t:2d} ({100.0 * p / t:5.1f}%)", flush=True)
    for f in failures[:8]:
        print(f"  FAIL {f['id']} ({', '.join(f['reasons'])})\n    exp: {f['expected']!r}\n    got: {f['got']!r}", flush=True)

    return {
        "label": label,
        "passed": passed,
        "total": len(cases),
        "accuracy_pct": round(pct, 2),
        "median_ms": round(med_ms, 1),
        "by_category": {k: {"passed": v[0], "total": v[1]} for k, v in sorted(by_cat.items())},
        "failures": failures,
    }


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--model", required=True)
    parser.add_argument("--run-name", required=True)
    parser.add_argument("--train-path", type=Path, default=Path("/content/hex-data/train_chat.jsonl"))
    parser.add_argument("--val-path", type=Path, default=Path("/content/hex-data/val_chat.jsonl"))
    parser.add_argument("--benchmark-path", type=Path, default=SCRIPT_DIR / "eval_benchmark.jsonl")
    parser.add_argument("--output-dir", type=Path, default=Path("/content/hex-runs"))
    parser.add_argument("--quant", default="q4_k_m", help="Comma-separated GGUF quants, e.g. q4_k_m,q8_0")
    parser.add_argument("--epochs", type=int, default=3)
    parser.add_argument("--lora-rank", type=int, default=32)
    parser.add_argument("--lr", type=float, default=2e-4)
    parser.add_argument("--max-seq-len", type=int, default=1024)
    args = parser.parse_args()

    from unsloth import FastLanguageModel, is_bfloat16_supported
    from unsloth.chat_templates import train_on_responses_only
    from datasets import load_dataset
    from trl import SFTConfig, SFTTrainer

    run_dir = args.output_dir / args.run_name
    run_dir.mkdir(parents=True, exist_ok=True)
    model_lower = args.model.lower()
    is_qwen3 = "qwen3" in model_lower
    is_gemma4 = "gemma-4" in model_lower
    is_vision = False

    print(f"\n{'='*70}\nStarting run '{args.run_name}' with base model: {args.model}\n{'='*70}", flush=True)
    started = time.time()

    try:
        model, tokenizer = FastLanguageModel.from_pretrained(
            model_name=args.model,
            max_seq_length=args.max_seq_len,
            dtype=None,
            load_in_4bit=True,
        )
    except Exception as exc:
        print(f"FastLanguageModel failed ({exc}); retrying with FastVisionModel...", flush=True)
        from unsloth import FastVisionModel
        is_vision = True
        model, tokenizer = FastVisionModel.from_pretrained(
            model_name=args.model,
            max_seq_length=args.max_seq_len,
            load_in_4bit=True,
        )

    if is_vision:
        from unsloth import FastVisionModel
        model = FastVisionModel.get_peft_model(
            model,
            finetune_vision_layers=False,
            finetune_language_layers=True,
            finetune_attention_modules=True,
            finetune_mlp_modules=True,
            r=args.lora_rank,
            lora_alpha=args.lora_rank,
            lora_dropout=0,
            bias="none",
            random_state=42,
        )
    else:
        model = FastLanguageModel.get_peft_model(
            model,
            r=args.lora_rank,
            target_modules=[
                "q_proj", "k_proj", "v_proj", "o_proj",
                "gate_proj", "up_proj", "down_proj",
            ],
            lora_alpha=args.lora_rank,
            lora_dropout=0,
            bias="none",
            use_gradient_checkpointing="unsloth",
            random_state=42,
        )

    text_tok = getattr(tokenizer, "tokenizer", tokenizer)

    def render_chat(messages: list[dict], add_generation_prompt: bool = False) -> str:
        kwargs = {"tokenize": False, "add_generation_prompt": add_generation_prompt}
        if is_qwen3 or is_gemma4:
            kwargs["enable_thinking"] = False
        try:
            return text_tok.apply_chat_template(messages, **kwargs)
        except TypeError:
            kwargs.pop("enable_thinking", None)
            return text_tok.apply_chat_template(messages, **kwargs)
        except Exception:
            # Fallback if a tokenizer rejects system role: merge system into user message.
            merged = []
            sys_buf = ""
            for m in messages:
                if m["role"] == "system":
                    sys_buf = m["content"]
                elif m["role"] == "user" and sys_buf:
                    merged.append({"role": "user", "content": sys_buf + "\n\n" + m["content"]})
                    sys_buf = ""
                else:
                    merged.append(m)
            kwargs.pop("enable_thinking", None)
            return text_tok.apply_chat_template(merged, **kwargs)

    cases = [
        json.loads(line)
        for line in args.benchmark_path.read_text(encoding="utf-8").splitlines()
        if line.strip()
    ]

    before_metrics = run_benchmark(f"BEFORE ({args.run_name})", model, tokenizer, cases, render_chat, is_vision=is_vision)

    raw_train = load_dataset("json", data_files=str(args.train_path), split="train")
    raw_val = load_dataset("json", data_files=str(args.val_path), split="train")

    def format_batch(examples):
        return {"text": [render_chat(msgs, add_generation_prompt=False) for msgs in examples["messages"]]}

    train_ds = raw_train.map(format_batch, batched=True, remove_columns=raw_train.column_names)
    val_ds = raw_val.map(format_batch, batched=True, remove_columns=raw_val.column_names)

    sample = train_ds[0]["text"]
    print("Formatted sample preview:\n" + sample[:500] + "\n---", flush=True)

    if is_vision:
        from unsloth import FastVisionModel
        FastVisionModel.for_training(model)
    else:
        FastLanguageModel.for_training(model)

    trainer = SFTTrainer(
        model=model,
        tokenizer=text_tok,
        train_dataset=train_ds,
        eval_dataset=val_ds,
        dataset_text_field="text",
        max_seq_length=args.max_seq_len,
        packing=False,
        args=SFTConfig(
            output_dir=str(run_dir / "checkpoints"),
            per_device_train_batch_size=8,
            gradient_accumulation_steps=2,
            per_device_eval_batch_size=8,
            num_train_epochs=args.epochs,
            learning_rate=args.lr,
            warmup_steps=25,
            lr_scheduler_type="cosine",
            optim="adamw_8bit",
            weight_decay=0.01,
            fp16=not is_bfloat16_supported(),
            bf16=is_bfloat16_supported(),
            logging_steps=25,
            eval_strategy="steps",
            eval_steps=100,
            save_strategy="steps",
            save_steps=100,
            save_total_limit=2,
            load_best_model_at_end=True,
            metric_for_best_model="eval_loss",
            seed=42,
            report_to="none",
        ),
    )

    # Auto-detect exact instruction / response delimiters for response-only loss masking.
    marker_pairs = [
        ("<start_of_turn>user\n", "<start_of_turn>model\n"),
        ("<|turn>user\n", "<|turn>model\n<|thought|>\n\n<|/thought|>\n\n"),
        ("<|turn>user\n", "<|turn>model\n"),
        ("<|im_start|>user\n", "<|im_start|>assistant\n<think>\n\n</think>\n\n"),
        ("<|im_start|>user\n", "<|im_start|>assistant\n"),
    ]
    chosen = None
    for ip, rp in marker_pairs:
        if ip in sample and rp in sample:
            chosen = (ip, rp)
            break
    if chosen:
        print(f"Using train_on_responses_only markers: {chosen}", flush=True)
        trainer = train_on_responses_only(trainer, instruction_part=chosen[0], response_part=chosen[1])
    else:
        print("Warning: could not match response-only delimiters; training on full sequence.", flush=True)

    train_t0 = time.time()
    train_stats = trainer.train()
    train_sec = round(time.time() - train_t0, 1)
    print(f"Training finished in {train_sec}s: {train_stats.metrics}", flush=True)

    after_metrics = run_benchmark(f"AFTER ({args.run_name})", model, tokenizer, cases, render_chat, is_vision=is_vision)

    # Export GGUF(s) + Modelfile
    export_dir = run_dir / "export"
    export_dir.mkdir(parents=True, exist_ok=True)
    quants = [q.strip() for q in args.quant.split(",") if q.strip()]
    gguf_files = []
    gguf_error = None
    try:
        model.save_pretrained_gguf(str(export_dir), tokenizer, quantization_method=quants)
        gguf_files = sorted(p.name for p in export_dir.glob("*.gguf"))
        # Unsloth sometimes writes gguf into CWD or run_dir; collect any stray ones if export_dir is empty.
        if not gguf_files:
            for p in sorted(run_dir.rglob("*.gguf")):
                dst = export_dir / p.name
                if p != dst:
                    p.rename(dst)
            gguf_files = sorted(p.name for p in export_dir.glob("*.gguf"))
    except Exception as exc:
        gguf_error = str(exc)
        print(f"GGUF export failed for {args.run_name}: {exc}", flush=True)

    if gguf_files:
        text_ggufs = [f for f in gguf_files if "mmproj" not in f.lower()]
        primary_gguf = text_ggufs[0] if text_ggufs else gguf_files[0]
        if is_qwen3:
            modelfile = f'''FROM ./{primary_gguf}

TEMPLATE """{{{{- if .System }}}}<|im_start|>system
{{{{ .System }}}}<|im_end|>
{{{{- end }}}}
{{{{- range .Messages }}}}
{{{{- if eq .Role "user" }}}}<|im_start|>user
{{{{ .Content }}}}<|im_end|>
{{{{- else if eq .Role "assistant" }}}}<|im_start|>assistant
<think>

</think>

{{{{ .Content }}}}<|im_end|>
{{{{- end }}}}
{{{{- end }}}}<|im_start|>assistant
<think>

</think>

"""

SYSTEM """{schema.FINETUNED_SYSTEM_PROMPT}"""

PARAMETER temperature 0
PARAMETER top_p 1
PARAMETER repeat_penalty 1.05
PARAMETER num_ctx 2048
PARAMETER stop "<|im_start|>"
PARAMETER stop "<|im_end|>"
'''
        else:
            modelfile = f'''FROM ./{primary_gguf}

SYSTEM """{schema.FINETUNED_SYSTEM_PROMPT}"""

PARAMETER temperature 0
PARAMETER top_p 1
PARAMETER repeat_penalty 1.05
PARAMETER num_ctx 2048
'''
        (export_dir / "Modelfile").write_text(modelfile, encoding="utf-8")

    summary = {
        "run_name": args.run_name,
        "base_model": args.model,
        "train_seconds": train_sec,
        "total_seconds": round(time.time() - started, 1),
        "before": before_metrics,
        "after": after_metrics,
        "gguf_files": gguf_files,
        "gguf_error": gguf_error,
    }
    (run_dir / "metrics.json").write_text(json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8")
    print(f"Saved metrics -> {run_dir / 'metrics.json'} | GGUFs: {gguf_files}", flush=True)

    del model, trainer, tokenizer
    gc.collect()
    torch.cuda.empty_cache()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
