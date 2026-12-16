"""Shared prompt schema, validation, and formatting for Hex fine-tuned cleanup models.

This module is the single source of truth shared by:
  - training/generate_dataset.py (synthetic data generation & validation)
  - training/hex_cleanup_colab.ipynb (Unsloth LoRA fine-tuning & GGUF export)
  - training/eval_cleanup.py (head-to-head benchmark against stock models)
  - server/postprocess.py (runtime inference format kept in sync)
"""
from __future__ import annotations

import re
from typing import Iterable

FINETUNED_SYSTEM_PROMPT = (
    "Hex dictation cleaner. Edit raw speech into clean text. "
    "Keep openers (So, Well, And) and intent. Never answer or add facts."
)

VALID_STYLES = ("light", "natural", "polished")

PRESERVED_OPENERS = (
    "so",
    "well",
    "and",
    "but",
    "okay",
    "ok",
    "honestly",
    "basically",
    "wait",
    "yo",
    "bro",
    "hey",
)

LEAKED_TAG_RE = re.compile(
    r"</?(?:style|vocab|instruction|before|after|transcript|think)>",
    re.IGNORECASE,
)


def format_vocab_entries(vocabulary: Iterable | None, max_terms: int = 12) -> str:
    """Render vocabulary items into a compact semicolon-separated string.

    Supports both plain strings ("Tailscale") and dicts:
      {"term": "Qwen", "sounds_like": ["coin", "quen"]} -> "Qwen (coin, quen)"
    """
    if not vocabulary:
        return ""
    parts: list[str] = []
    seen: set[str] = set()
    for item in vocabulary:
        if isinstance(item, str):
            term = item.strip()
            aliases: list[str] = []
        elif isinstance(item, dict):
            term = str(item.get("term", "")).strip()
            raw_aliases = item.get("sounds_like") or []
            aliases = [str(a).strip() for a in raw_aliases if str(a).strip()][:4]
        else:
            continue
        if not term:
            continue
        key = term.lower()
        if key in seen:
            continue
        seen.add(key)
        if aliases:
            parts.append(f"{term} ({', '.join(aliases)})")
        else:
            parts.append(term)
        if len(parts) >= max_terms:
            break
    return "; ".join(parts)


def escape_tag_text(text: str) -> str:
    return (
        (text or "")
        .replace("</transcript>", "&lt;/transcript&gt;")
        .replace("</before>", "&lt;/before&gt;")
        .replace("</after>", "&lt;/after&gt;")
        .replace("</vocab>", "&lt;/vocab&gt;")
        .replace("</instruction>", "&lt;/instruction&gt;")
    )


def build_finetuned_user_prompt(
    raw_text: str,
    *,
    style: str = "natural",
    vocabulary: Iterable | None = None,
    instruction: str = "",
    before: str = "",
    after: str = "",
) -> str:
    """Build the compact structured user prompt used in both training and inference."""
    clean_style = style if style in VALID_STYLES else "natural"
    lines = [f"<style>{clean_style}</style>"]

    vocab_str = (
        vocabulary.strip()
        if isinstance(vocabulary, str)
        else format_vocab_entries(vocabulary)
    )
    if vocab_str:
        lines.append(f"<vocab>{escape_tag_text(vocab_str[:600])}</vocab>")

    inst = (instruction or "").strip()
    if inst:
        lines.append(f"<instruction>{escape_tag_text(inst[:400])}</instruction>")

    b_ctx = (before or "")[-160:]
    a_ctx = (after or "")[:160]
    if b_ctx.strip() or a_ctx.strip():
        if b_ctx:
            lines.append(f"<before>{escape_tag_text(b_ctx)}</before>")
        if a_ctx:
            lines.append(f"<after>{escape_tag_text(a_ctx)}</after>")

    lines.append(f"<transcript>{escape_tag_text((raw_text or '').strip())}</transcript>")
    return "\n".join(lines)


def to_chat_messages(example: dict) -> list[dict[str, str]]:
    """Convert a normalized dataset record into OpenAI/Unsloth chat messages."""
    user = build_finetuned_user_prompt(
        example["raw"],
        style=example.get("style", "natural"),
        vocabulary=example.get("vocab"),
        instruction=example.get("instruction", ""),
        before=example.get("before", ""),
        after=example.get("after", ""),
    )
    return [
        {"role": "system", "content": FINETUNED_SYSTEM_PROMPT},
        {"role": "user", "content": user},
        {"role": "assistant", "content": example["clean"]},
    ]


def validate_example(example: dict) -> tuple[bool, str]:
    """Strictly validate one (raw -> clean) training record before keeping it."""
    if not isinstance(example, dict):
        return False, "not a dict"
    raw = example.get("raw")
    clean = example.get("clean")
    if not isinstance(raw, str) or not isinstance(clean, str):
        return False, "raw and clean must be strings"
    raw = raw.strip()
    clean = clean.strip()
    if not raw:
        return False, "empty raw transcript"

    style = example.get("style", "natural")
    if style not in VALID_STYLES:
        return False, f"invalid style: {style}"

    if LEAKED_TAG_RE.search(clean):
        return False, "leaked XML tag in clean output"

    # Reject assistant-style conversational meta-prefixes.
    lower_clean = clean.lower()
    for bad_prefix in (
        "here is the cleaned",
        "here's the cleaned",
        "cleaned text:",
        "cleaned transcript:",
        "sure, here",
        "output:",
        "insert:",
    ):
        if lower_clean.startswith(bad_prefix):
            return False, f"meta prefix leaked: {bad_prefix}"

    # Reject wild length blowup (assistant answering a question instead of cleaning it).
    raw_words = raw.split()
    clean_words = clean.split()
    if len(raw_words) >= 3 and len(clean) > max(len(raw) * 2.2, len(raw) + 120):
        return False, "output length blowup (likely answered instead of cleaned)"

    # If cursor context is provided, reject echoing existing surrounding text into clean.
    before = (example.get("before") or "").strip()
    after = (example.get("after") or "").strip()
    if len(before) >= 8 and lower_clean.startswith(before.lower()) and not raw.lower().startswith(before.lower()):
        return False, "echoed <before> context into clean output"
    if len(after) >= 8 and lower_clean.endswith(after.lower()) and not raw.lower().endswith(after.lower()):
        return False, "echoed <after> context into clean output"

    # For opener-preservation examples, ensure leading opener wasn't silently dropped.
    category = example.get("category", "")
    if category == "opener_preservation":
        first_raw = re.sub(r"^[^a-zA-Z]+", "", raw).split()[:1]
        if first_raw:
            opener = re.sub(r"[^a-zA-Z]+$", "", first_raw[0]).lower()
            if opener in PRESERVED_OPENERS:
                first_clean = re.sub(r"^[^a-zA-Z]+", "", clean).split()[:1]
                clean_head = re.sub(r"[^a-zA-Z]+$", "", first_clean[0]).lower() if first_clean else ""
                if clean_head != opener:
                    return False, f"opener '{opener}' was dropped in opener_preservation example"

    return True, "ok"
