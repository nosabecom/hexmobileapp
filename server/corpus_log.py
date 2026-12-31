"""Private append-only JSONL corpus logger for fine-tuning Hex cleanup models.

Stores every server transcription, post-processing result (including guardrail
rejections), offline client dictation, and user post-insertion correction in
monthly JSONL files under `server/logs/` with deterministic client-ID dedupe.
"""
from collections import Counter, deque
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import threading
import uuid

SCHEMA_VERSION = 1
MAX_INGEST_BYTES = 2 * 1024 * 1024
MAX_INGEST_EVENTS = 500
MAX_STRING_CHARS = 32768
MAX_SEEN_IDS = 50000
ALLOWED_CLIENT_EVENT_TYPES = {
    'client_correction',
    'client_transcription',
    'client_feedback',
}


def utc_now_iso():
    return datetime.now(timezone.utc).isoformat(timespec='milliseconds').replace('+00:00', 'Z')


def _month_key(ts_iso):
    if isinstance(ts_iso, str) and len(ts_iso) >= 7 and ts_iso[4] == '-':
        ym = ts_iso[:7]
        if ym[:4].isdigit() and ym[5:7].isdigit():
            return ym
    return datetime.now(timezone.utc).strftime('%Y-%m')


def _clamp_value(value, depth=0):
    if depth > 4:
        return None
    if value is None or isinstance(value, (bool, int, float)):
        return value
    if isinstance(value, str):
        return value[:MAX_STRING_CHARS]
    if isinstance(value, list):
        return [_clamp_value(item, depth + 1) for item in value[:128]]
    if isinstance(value, dict):
        out = {}
        for idx, (k, v) in enumerate(value.items()):
            if idx >= 64:
                break
            if isinstance(k, str):
                out[k[:128]] = _clamp_value(v, depth + 1)
        return out
    return str(value)[:MAX_STRING_CHARS]


class CorpusLogger:
    """Thread-safe monthly JSONL event log with bounded client_event_id dedupe."""

    def __init__(self, log_dir, enabled=True):
        self.log_dir = Path(log_dir) if log_dir is not None else None
        self.enabled = bool(enabled and self.log_dir is not None)
        self._lock = threading.Lock()
        self._seen_order = deque()
        self._seen_set = set()
        self._seen_path = (self.log_dir / '.seen-client-ids.txt') if self.enabled else None
        if self.enabled:
            self.log_dir.mkdir(parents=True, exist_ok=True)
            self._load_seen_ids()

    def _load_seen_ids(self):
        if not self._seen_path or not self._seen_path.exists():
            return
        try:
            lines = self._seen_path.read_text(encoding='utf-8').splitlines()
        except OSError:
            return
        for raw in lines[-MAX_SEEN_IDS:]:
            cid = raw.strip()
            if cid and cid not in self._seen_set:
                self._seen_order.append(cid)
                self._seen_set.add(cid)

    def _remember_client_id(self, client_event_id):
        if not client_event_id:
            return
        self._seen_order.append(client_event_id)
        self._seen_set.add(client_event_id)
        trimmed = False
        while len(self._seen_order) > MAX_SEEN_IDS:
            oldest = self._seen_order.popleft()
            self._seen_set.discard(oldest)
            trimmed = True
        if not self._seen_path:
            return
        try:
            if trimmed:
                tmp = self._seen_path.with_suffix('.tmp')
                self._write_private_text(tmp, '\n'.join(self._seen_order) + '\n')
                os.replace(tmp, self._seen_path)
            else:
                self._append_private_line(self._seen_path, client_event_id)
        except OSError:
            pass

    @staticmethod
    def _write_private_text(path, content):
        if os.name != 'nt':
            fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            with os.fdopen(fd, 'w', encoding='utf-8') as fh:
                fh.write(content)
                fh.flush()
        else:
            with path.open('w', encoding='utf-8') as fh:
                fh.write(content)
                fh.flush()

    @staticmethod
    def _append_private_line(path, line):
        if os.name != 'nt':
            fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600)
            with os.fdopen(fd, 'a', encoding='utf-8') as fh:
                fh.write(line + '\n')
                fh.flush()
        else:
            with path.open('a', encoding='utf-8') as fh:
                fh.write(line + '\n')
                fh.flush()

    def _append_record(self, record):
        if not self.enabled:
            return False
        ts = record.get('ts') or utc_now_iso()
        record['ts'] = ts
        record.setdefault('schema_version', SCHEMA_VERSION)
        record.setdefault('event_id', uuid.uuid4().hex)
        target = self.log_dir / f"events-{_month_key(ts)}.jsonl"
        line = json.dumps(record, ensure_ascii=False, separators=(',', ':'))
        self._append_private_line(target, line)
        return True

    def log_server_event(self, event_type, fields):
        """Append a server-generated transcription or postprocess event."""
        if not self.enabled:
            return None
        record = {
            'schema_version': SCHEMA_VERSION,
            'event_id': uuid.uuid4().hex,
            'ts': utc_now_iso(),
            'event_type': str(event_type),
        }
        for k, v in (fields or {}).items():
            if v is not None:
                record[k] = _clamp_value(v)
        with self._lock:
            self._append_record(record)
        return record['event_id']

    def ingest_client_events(self, payload):
        """Validate, deduplicate, and append client-submitted events."""
        if not self.enabled:
            return {'accepted': 0, 'duplicates': 0, 'enabled': False}
        if isinstance(payload, dict) and isinstance(payload.get('events'), list):
            raw_events = payload['events']
        elif isinstance(payload, dict) and isinstance(payload.get('event_type'), str):
            raw_events = [payload]
        else:
            raise ValueError('Expected {"events": [...]} or a single event object with event_type')

        if len(raw_events) > MAX_INGEST_EVENTS:
            raise ValueError(f'At most {MAX_INGEST_EVENTS} events per request')

        validated = []
        for idx, item in enumerate(raw_events):
            if not isinstance(item, dict):
                raise ValueError(f'Event {idx} must be a JSON object')
            etype = str(item.get('event_type', '')).strip()
            if etype not in ALLOWED_CLIENT_EVENT_TYPES:
                raise ValueError(f'Unsupported event_type: {etype!r}')
            clean = _clamp_value(item)
            clean['event_type'] = etype
            clean['schema_version'] = SCHEMA_VERSION
            clean['event_id'] = uuid.uuid4().hex
            clean['received_ts'] = utc_now_iso()
            if not isinstance(clean.get('ts'), str) or not clean['ts'].strip():
                clean['ts'] = clean['received_ts']
            cid = clean.get('client_event_id')
            if cid is not None:
                cid = str(cid).strip()[:256]
                clean['client_event_id'] = cid or None
            validated.append(clean)

        accepted = 0
        duplicates = 0
        with self._lock:
            for record in validated:
                cid = record.get('client_event_id')
                if cid and cid in self._seen_set:
                    duplicates += 1
                    continue
                self._append_record(record)
                if cid:
                    self._remember_client_id(cid)
                accepted += 1
        return {'accepted': accepted, 'duplicates': duplicates, 'enabled': True}

    def list_files(self):
        if not self.enabled or not self.log_dir.exists():
            return []
        return sorted(self.log_dir.glob('events-*.jsonl'))

    def stats(self):
        if not self.enabled:
            return {'enabled': False, 'total_events': 0, 'by_type': {}, 'by_machine': {}, 'files': []}
        by_type = Counter()
        by_machine = Counter()
        total = 0
        total_bytes = 0
        last_ts = None
        files_meta = []
        with self._lock:
            files = self.list_files()
            for path in files:
                try:
                    size = path.stat().st_size
                except OSError:
                    continue
                total_bytes += size
                file_count = 0
                try:
                    with path.open('r', encoding='utf-8') as fh:
                        for raw_line in fh:
                            line = raw_line.strip()
                            if not line:
                                continue
                            try:
                                obj = json.loads(line)
                            except ValueError:
                                continue
                            total += 1
                            file_count += 1
                            by_type[str(obj.get('event_type') or 'unknown')] += 1
                            machine = obj.get('machine') or obj.get('source') or 'server'
                            by_machine[str(machine)] += 1
                            ts = obj.get('ts')
                            if isinstance(ts, str) and (last_ts is None or ts > last_ts):
                                last_ts = ts
                except OSError:
                    continue
                files_meta.append({'name': path.name, 'bytes': size, 'events': file_count})
        return {
            'enabled': True,
            'total_events': total,
            'total_bytes': total_bytes,
            'last_event_ts': last_ts,
            'by_type': dict(by_type),
            'by_machine': dict(by_machine),
            'files': files_meta,
        }

    def export_ndjson(self, since=None, event_type=None, limit=None):
        """Return matching JSONL lines as a single UTF-8 string."""
        if not self.enabled:
            return ''
        since_prefix = (since or '').strip()
        wanted_type = (event_type or '').strip()
        out = []
        with self._lock:
            for path in self.list_files():
                try:
                    with path.open('r', encoding='utf-8') as fh:
                        for raw_line in fh:
                            line = raw_line.strip()
                            if not line:
                                continue
                            if since_prefix or wanted_type:
                                try:
                                    obj = json.loads(line)
                                except ValueError:
                                    continue
                                if since_prefix and str(obj.get('ts', '')) < since_prefix:
                                    continue
                                if wanted_type and obj.get('event_type') != wanted_type:
                                    continue
                            out.append(line)
                            if limit and len(out) >= limit:
                                return '\n'.join(out) + '\n'
                except OSError:
                    continue
        return ('\n'.join(out) + '\n') if out else ''
