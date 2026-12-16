#!/usr/bin/env python3
"""Head-to-head benchmark for Hex cleanup models (fine-tuned vs. stock Ollama/API).

Runs training/eval_benchmark.jsonl through server/postprocess.py's real PostProcessor
so latency, prompt format, guardrails, and fit_to_context match live Hex Mobile.

Examples:
  # Benchmark your fine-tuned model in Ollama on Godseye:
  python3 training/eval_cleanup.py --provider ollama --model hex-cleanup

  # Compare against stock qwen2.5:3b:
  python3 training/eval_cleanup.py --provider ollama --model qwen2.5:3b

  # Benchmark an OpenAI-compatible server (llama-server / Groq / OpenRouter):
  python3 training/eval_cleanup.py --provider openai --base-url http://127.0.0.1:8080/v1 --model hex-cleanup
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import statistics
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "server"))
from postprocess import PostProcessor  # noqa: E402


def score_case(case: dict, got: str) -> tuple[bool, list[str]]:
    reasons: list[str] = []
    if "must_start_with" in case and not got.startswith(case["must_start_with"]):
        reasons.append(f"start!={case['must_start_with']!r}")
    for tok in case.get("must_contain", []):
        if tok.lower() not in got.lower():
            reasons.append(f"missing:{tok!r}")
    for tok in case.get("must_not_contain", []):
        if tok.lower() in got.lower():
            reasons.append(f"forbidden:{tok!r}")
    if case.get("forbid_trailing_period") and got.endswith(".") and not got.endswith("..."):
        reasons.append("trailing_period")
    if case["clean"] == "" and got != "":
        reasons.append("expected_empty")
    if (
        case.get("category") == "cursor_context"
        and case.get("before", "").strip()
        and not case["before"].rstrip().endswith((".", "!", "?", "\n"))
    ):
        first_exp = case["clean"][:1]
        if first_exp.islower() and got[:1].isupper():
            reasons.append("expected_lowercase_start")
    return not reasons, reasons


def main() -> int:
    parser = argparse.ArgumentParser(description="Benchmark a Hex cleanup model.")
    parser.add_argument("--provider", default="ollama", choices=["rules", "bundled", "ollama", "openai", "anthropic"])
    parser.add_argument("--base-url", default="")
    parser.add_argument("--model", default="hex-cleanup")
    parser.add_argument("--api-key", default="")
    parser.add_argument("--benchmark", type=Path, default=ROOT / "training" / "eval_benchmark.jsonl")
    parser.add_argument("--category", default="", help="Optional filter for a single category.")
    parser.add_argument("--show-all", action="store_true", help="Print every case, not just failures.")
    args = parser.parse_args()

    cases = [
        json.loads(line)
        for line in args.benchmark.read_text(encoding="utf-8").splitlines()
        if line.strip()
    ]
    if args.category:
        cases = [c for c in cases if c.get("category") == args.category]
    if not cases:
        print("No benchmark cases matched.", file=sys.stderr)
        return 1

    pp = PostProcessor(
        defaults={
            "provider": args.provider,
            "base_url": args.base_url or None,
            "model": args.model,
            "api_key": args.api_key or None,
            "timeout_s": 20.0,
        },
        models_dir=ROOT / "server" / "models",
        backend="vulkan" if sys.platform == "win32" else "auto",
    )

    passed = 0
    by_cat: dict[str, list[int]] = {}
    latencies: list[int] = []
    fallbacks = 0
    failures: list[tuple[str, list[str], str, str, str | None]] = []

    for case in cases:
        pp._config["custom_instructions"] = case.get("instruction", "")
        res = pp.clean(
            case["raw"],
            vocabulary=case.get("vocab"),
            style=case.get("style", "natural"),
            before=case.get("before", ""),
            after=case.get("after", ""),
        )
        got = res["text"]
        latencies.append(int(res.get("postprocess_ms", 0)))
        if res.get("error"):
            fallbacks += 1
        ok, reasons = score_case(case, got)
        cat = case.get("category", "uncategorized")
        by_cat.setdefault(cat, [0, 0])
        by_cat[cat][1] += 1
        if ok:
            passed += 1
            by_cat[cat][0] += 1
            if args.show_all:
                print(f"PASS {case['id']:8s} ({res['postprocess_ms']} ms): {got!r}")
        else:
            failures.append((case["id"], reasons, case["clean"], got, res.get("error")))

    lat_sorted = sorted(latencies)
    p50 = statistics.median(lat_sorted) if lat_sorted else 0
    p95 = lat_sorted[min(len(lat_sorted) - 1, int(len(lat_sorted) * 0.95))] if lat_sorted else 0
    avg = statistics.mean(lat_sorted) if lat_sorted else 0

    print(f"\n=== Model: {args.provider}:{args.model} ===")
    print(f"Score:     {passed}/{len(cases)} ({100.0 * passed / len(cases):.1f}%)")
    print(f"Latency:   median={p50:.0f} ms | mean={avg:.0f} ms | p95={p95:.0f} ms | fallbacks={fallbacks}")
    print("\nBy category:")
    for cat, (p, t) in sorted(by_cat.items()):
        print(f"  {cat:24s}: {p:2d}/{t:2d} ({100.0 * p / t:5.1f}%)")

    if failures:
        print(f"\nFailures ({len(failures)}):")
        for cid, reasons, exp, got, err in failures:
            err_tag = f" [err: {err}]" if err else ""
            print(f"  {cid:8s} ({', '.join(reasons)}){err_tag}")
            print(f"    exp: {exp!r}")
            print(f"    got: {got!r}")
    pp.close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
