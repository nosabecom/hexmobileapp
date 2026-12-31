#!/usr/bin/env python3
"""Pull and correlate Hex corpus logs into reviewable fine-tune candidates.

Reads either local `server/logs/events-*.jsonl` files or pulls directly from
Godseye's authenticated `GET /logs/export` endpoint over Tailscale HTTPS.

Examples:
  python3 training/import_logs.py \
    --server-url https://godseye.tail3123d8.ts.net:8444 \
    --token-file server/.server-token \
    --output training/data/real_logs_candidates.jsonl

  python3 training/import_logs.py --logs-dir server/logs --summary-only
"""
import argparse
from collections import Counter
import json
from pathlib import Path
import sys
import urllib.parse
import urllib.request


def fetch_remote_ndjson(server_url, token, since=None):
    base = server_url.rstrip('/')
    url = f'{base}/logs/export'
    if since:
        url += '?' + urllib.parse.urlencode({'since': since})
    req = urllib.request.Request(url, headers={'Authorization': f'Bearer {token}'})
    with urllib.request.urlopen(req, timeout=30) as resp:
        return resp.read().decode('utf-8', errors='replace').splitlines()


def read_local_ndjson(logs_dir, since=None):
    lines = []
    for path in sorted(Path(logs_dir).glob('events-*.jsonl')):
        with path.open('r', encoding='utf-8') as fh:
            for raw in fh:
                line = raw.strip()
                if not line:
                    continue
                if since:
                    try:
                        obj = json.loads(line)
                        if str(obj.get('ts', '')) < since:
                            continue
                    except ValueError:
                        continue
                lines.append(line)
    return lines


def correlate_events(events):
    by_tid = {}
    transcriptions = []
    corrections = []
    client_transcriptions = []
    retries = []

    for ev in events:
        etype = ev.get('event_type')
        if etype == 'transcription':
            tid = ev.get('transcription_id')
            if tid:
                by_tid[tid] = ev
            transcriptions.append(ev)
        elif etype == 'client_correction':
            corrections.append(ev)
        elif etype == 'client_transcription':
            client_transcriptions.append(ev)
        elif etype == 'postprocess_retry':
            retries.append(ev)

    candidates = []

    # 1. Gold user corrections (highest value for fine-tuning!)
    for corr in corrections:
        tid = corr.get('transcription_id')
        parent = by_tid.get(tid) if tid else None
        raw_text = (
            (parent.get('raw_text') if parent else None)
            or corr.get('raw_text')
            or corr.get('inserted_text')
            or ''
        ).strip()
        corrected = (corr.get('corrected_text') or '').strip()
        inserted = (corr.get('inserted_text') or '').strip()
        if not raw_text or not corrected:
            continue
        candidates.append({
            'bucket': 'user_correction',
            'trigger': corr.get('trigger', 'unknown'),
            'ts': corr.get('ts'),
            'machine': corr.get('machine') or (parent.get('source') if parent else 'unknown'),
            'app': corr.get('app') or '',
            'transcription_id': tid or '',
            'style': (parent.get('cleanup_style') if parent else None) or 'natural',
            'vocab': (parent.get('vocab_selected') if parent else None) or [],
            'before': corr.get('before') or (parent.get('before') if parent else '') or '',
            'after': corr.get('after') or (parent.get('after') if parent else '') or '',
            'raw': raw_text,
            'model_output': (parent.get('cleaned_text') if parent else None) or inserted,
            'clean': corrected,
            'similarity': corr.get('similarity'),
            'edit_delay_ms': corr.get('edit_delay_ms'),
        })

    # 2. Guardrail rejections / cleanup failures (model failure modes!)
    for tr in transcriptions + retries:
        if tr.get('error') or tr.get('llm_rejected_output'):
            raw_text = (tr.get('raw_text') or '').strip()
            if not raw_text:
                continue
            candidates.append({
                'bucket': 'guardrail_or_error',
                'ts': tr.get('ts'),
                'machine': tr.get('source') or 'server',
                'transcription_id': tr.get('transcription_id') or '',
                'style': tr.get('cleanup_style') or 'natural',
                'vocab': tr.get('vocab_selected') or [],
                'before': tr.get('before') or '',
                'after': tr.get('after') or '',
                'raw': raw_text,
                'model_output': tr.get('llm_rejected_output') or tr.get('cleaned_text') or '',
                'clean': None,  # Needs human/teacher target review.
                'error': tr.get('error'),
                'cleanup_model': tr.get('cleanup_model') or '',
            })

    # 3. Clean server transcriptions (real-world speech distribution)
    corrected_tids = {c.get('transcription_id') for c in corrections if c.get('transcription_id')}
    for tr in transcriptions:
        tid = tr.get('transcription_id') or ''
        if tid in corrected_tids or tr.get('error') or tr.get('llm_rejected_output'):
            continue
        raw_text = (tr.get('raw_text') or '').strip()
        cleaned = (tr.get('cleaned_text') or '').strip()
        if not raw_text or not cleaned:
            continue
        candidates.append({
            'bucket': 'accepted_transcription',
            'ts': tr.get('ts'),
            'machine': tr.get('source') or 'server',
            'transcription_id': tid,
            'asr_model': tr.get('asr_model') or '',
            'style': tr.get('cleanup_style') or 'natural',
            'vocab': tr.get('vocab_selected') or [],
            'before': tr.get('before') or '',
            'after': tr.get('after') or '',
            'raw': raw_text,
            'clean': cleaned,
            'backend': tr.get('backend') or '',
        })

    # 4. Client-only transcriptions (NewEra history / offline failover / Android offline)
    for ct in client_transcriptions:
        raw_text = (ct.get('raw_text') or '').strip()
        final_text = (ct.get('final_text') or '').strip()
        if not raw_text and not final_text:
            continue
        candidates.append({
            'bucket': 'client_history',
            'ts': ct.get('ts'),
            'machine': ct.get('machine') or 'unknown',
            'client': ct.get('client') or '',
            'app': ct.get('app') or '',
            'asr_model': ct.get('asr_model') or '',
            'mode': ct.get('mode') or '',
            'raw': raw_text or final_text,
            'clean': final_text or raw_text,
        })

    return candidates


def main():
    parser = argparse.ArgumentParser(description='Export Hex corpus logs for fine-tuning.')
    parser.add_argument('--logs-dir', type=Path, default=None, help='Local directory with events-*.jsonl')
    parser.add_argument('--server-url', default=None, help='Godseye HTTPS URL (e.g. https://godseye.tail3123d8.ts.net:8444)')
    parser.add_argument('--token-file', type=Path, default=None, help='Path to server bearer token file')
    parser.add_argument('--since', default=None, help='Optional UTC ISO date/prefix filter (e.g. 2026-12-01)')
    parser.add_argument('--output', type=Path, default=None, help='Output JSONL path for candidates')
    parser.add_argument('--bucket', default=None, help='Filter output to one bucket (user_correction, guardrail_or_error, accepted_transcription, client_history)')
    parser.add_argument('--summary-only', action='store_true', help='Print summary stats only')
    args = parser.parse_args()

    if args.server_url:
        if not args.token_file or not args.token_file.exists():
            raise SystemExit('--token-file is required with --server-url')
        token = args.token_file.read_text(encoding='utf-8').strip()
        lines = fetch_remote_ndjson(args.server_url, token, since=args.since)
    else:
        logs_dir = args.logs_dir or (Path(__file__).resolve().parents[1] / 'server' / 'logs')
        if not logs_dir.exists():
            raise SystemExit(f'Logs directory not found: {logs_dir}')
        lines = read_local_ndjson(logs_dir, since=args.since)

    events = []
    for line in lines:
        try:
            events.append(json.loads(line))
        except ValueError:
            continue

    by_type = Counter(e.get('event_type', 'unknown') for e in events)
    by_machine = Counter(e.get('machine') or e.get('source') or 'server' for e in events)
    candidates = correlate_events(events)
    by_bucket = Counter(c['bucket'] for c in candidates)

    print(f'Loaded {len(events)} raw events')
    print('  By event_type:', dict(by_type))
    print('  By machine/source:', dict(by_machine))
    print('  Correlated buckets:', dict(by_bucket))

    if args.summary_only or not args.output:
        return

    filtered = [c for c in candidates if not args.bucket or c['bucket'] == args.bucket]
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with args.output.open('w', encoding='utf-8') as fh:
        for row in filtered:
            fh.write(json.dumps(row, ensure_ascii=False) + '\n')
    print(f'Wrote {len(filtered)} candidates -> {args.output}')


if __name__ == '__main__':
    main()
