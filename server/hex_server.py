"""Private, bounded WAV transcription endpoint. Audio lives only in RAM."""
import argparse
import array
import base64
import hmac
import io
import json
import logging
import math
import os
from pathlib import Path
import re
import secrets
import socket
import struct
import threading
import time
from urllib.parse import parse_qs, urlsplit
import uuid
import warnings
import wave
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from corpus_log import CorpusLogger, MAX_INGEST_BYTES
from customizations import CustomizationStore, MAX_SETTINGS_BYTES
from postprocess import PostProcessor, MAX_CONFIG_BYTES, MAX_POSTPROCESS_TEXT_BYTES

try:
    with warnings.catch_warnings():
        warnings.simplefilter('ignore', DeprecationWarning)
        import audioop as _audioop
except ImportError:
    _audioop = None

MAX_BYTES = 16000 * 2 * 120 + 44
MAX_OPENAI_SECONDS = 300
MAX_OPENAI_BYTES = 16000 * 2 * MAX_OPENAI_SECONDS + 256 * 1024
_BOUNDARY_RE = re.compile(r'(?:^|;)\s*boundary=(?:"([^"]+)"|([^;\s]+))', re.IGNORECASE)
_DISPOSITION_NAME_RE = re.compile(r'(?:^|;)\s*name=(?:"([^"]+)"|([^;\s]+))', re.IGNORECASE)
_DISPOSITION_FILENAME_RE = re.compile(r'(?:^|;)\s*filename=(?:"([^"]*)"|([^;\s]*))', re.IGNORECASE)


class HexHTTPServer(ThreadingHTTPServer):
    # Windows SO_REUSEADDR permits multiple listeners on the same address. A
    # stale process must fail visibly rather than serving alternating snapshots.
    allow_reuse_address = os.name != 'nt'

    def server_bind(self):
        if os.name == 'nt':
            self.socket.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        super().server_bind()


def _decode_context_header(raw):
    if not raw or len(raw) > 512:
        return ''
    try:
        return base64.b64decode(raw.strip(), validate=True).decode('utf-8')[:256]
    except (ValueError, UnicodeError):
        return ''


def validate_wav(data, max_seconds=120):
    try:
        with wave.open(io.BytesIO(data)) as audio:
            if (audio.getnchannels(), audio.getsampwidth(), audio.getframerate(), audio.getcomptype()) != (1, 2, 16000, "NONE"):
                raise ValueError("Expected mono 16 kHz PCM16 WAV")
            frames = audio.getnframes()
            if not 1600 <= frames <= 16000 * max_seconds:
                raise ValueError(f"Audio must be 0.1–{max_seconds} seconds")
            pcm = audio.readframes(frames)
            if len(pcm) != frames * 2:
                raise ValueError("Truncated WAV")
            if _audioop is not None:
                return _audioop.rms(pcm, 2) / 32768
            samples = array.array('h')
            samples.frombytes(pcm)
            step = max(1, frames // 16000)
            sampled = samples[::step]
            energy = sum(sample * sample for sample in sampled)
            return math.sqrt(energy / len(sampled)) / 32768
    except (wave.Error, EOFError) as error:
        raise ValueError("Invalid WAV") from error


def parse_multipart_form_data(content_type, body):
    """Parse a binary-safe multipart/form-data payload without external deps."""
    match = _BOUNDARY_RE.search(content_type or '')
    if not match:
        raise ValueError("Missing multipart boundary")
    boundary_str = (match.group(1) or match.group(2) or '').strip()
    if not boundary_str or len(boundary_str) > 200:
        raise ValueError("Invalid multipart boundary")
    delimiter = b'--' + boundary_str.encode('latin-1', errors='strict')
    segments = body.split(delimiter)
    if len(segments) < 3:
        raise ValueError("Malformed multipart body")
    fields = {}
    files = {}
    for segment in segments[1:]:
        if segment.startswith(b'--'):
            break
        if segment.startswith(b'\r\n'):
            segment = segment[2:]
        elif segment.startswith(b'\n'):
            segment = segment[1:]
        else:
            continue
        sep = b'\r\n\r\n'
        idx = segment.find(sep)
        if idx == -1:
            sep = b'\n\n'
            idx = segment.find(sep)
        if idx == -1:
            raise ValueError("Malformed multipart part headers")
        raw_headers = segment[:idx].decode('latin-1', errors='replace')
        payload = segment[idx + len(sep):]
        if payload.endswith(b'\r\n'):
            payload = payload[:-2]
        elif payload.endswith(b'\n'):
            payload = payload[:-1]
        disposition = ''
        for line in raw_headers.splitlines():
            if ':' in line:
                k, v = line.split(':', 1)
                if k.strip().lower() == 'content-disposition':
                    disposition = v.strip()
                    break
        name_match = _DISPOSITION_NAME_RE.search(disposition)
        if not name_match:
            continue
        field_name = name_match.group(1) or name_match.group(2)
        if _DISPOSITION_FILENAME_RE.search(disposition) or field_name == 'file':
            files[field_name] = payload
        else:
            fields[field_name] = payload.decode('utf-8', errors='replace')
    return fields, files


def _extract_prompt_terms(prompt_text, max_terms=64):
    """Extract concise vocabulary hints from an OpenAI Transcriptions prompt field."""
    if not prompt_text:
        return []
    terms = []
    seen = set()
    for part in re.split(r'[\r\n,;]+', prompt_text):
        term = part.strip()
        if not term or len(term) > 64:
            continue
        key = term.lower()
        if key in seen:
            continue
        seen.add(key)
        terms.append(term)
        if len(terms) >= max_terms:
            break
    return terms


def _resolve_openai_model(requested_model, store, default_model):
    """Map an OpenAI-style model parameter to a known Hex server model ID."""
    if store is None:
        return default_model
    candidate = (requested_model or '').strip()
    if candidate and candidate.lower() not in ('default', 'auto', 'hex'):
        try:
            store.definition(candidate)
            return candidate
        except ValueError:
            pass
    return store.active_model(default_model)


def _resolve_model(requested_model, store, default_model):
    """Resolve X-Hex-Model. Missing, blank or "auto" follows the shared active model."""
    candidate = (requested_model or '').strip()
    if candidate and candidate.lower() != 'auto':
        return candidate
    return store.active_model(default_model) if store is not None else default_model


def wav_duration_ms(data):
    try:
        with wave.open(io.BytesIO(data)) as audio:
            rate = audio.getframerate() or 16000
            return round((audio.getnframes() / rate) * 1000)
    except (wave.Error, EOFError, ZeroDivisionError):
        return max(0, round((len(data) - 44) / 32.0))


def make_server(
    host,
    port,
    token,
    transcribe,
    model_name,
    store=None,
    customizations=None,
    postprocessor=None,
    corpus_logger=None,
):
    gate = threading.Lock()

    def _safe_log(event_type, fields):
        if corpus_logger is None or not corpus_logger.enabled:
            return
        try:
            corpus_logger.log_server_event(event_type, fields)
        except Exception:
            logging.exception('Corpus logging failed')

    class Handler(BaseHTTPRequestHandler):
        protocol_version = 'HTTP/1.1'

        def setup(self):
            super().setup()
            self.connection.settimeout(15)

        def log_message(self, *_):
            pass  # No transcripts, authorization headers or request details in stdout/stderr logs.

        def reply(self, status, payload, extra_headers=None):
            data = json.dumps(payload).encode()
            self.send_response(status)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(data)))
            self.send_header('Cache-Control', 'no-store')
            if extra_headers:
                for hk, hv in extra_headers.items():
                    self.send_header(hk, str(hv))
            self.end_headers()
            try:
                self.wfile.write(data)
            except (BrokenPipeError, ConnectionResetError):
                pass

        def reply_text(self, status, text, content_type='text/plain; charset=utf-8', extra_headers=None):
            data = (text or '').encode('utf-8')
            self.send_response(status)
            self.send_header('Content-Type', content_type)
            self.send_header('Content-Length', str(len(data)))
            self.send_header('Cache-Control', 'no-store')
            if extra_headers:
                for hk, hv in extra_headers.items():
                    self.send_header(hk, str(hv))
            self.end_headers()
            try:
                self.wfile.write(data)
            except (BrokenPipeError, ConnectionResetError):
                pass

        def authorized(self):
            if not hmac.compare_digest(self.headers.get('Authorization', ''), 'Bearer ' + token):
                self.close_connection = True
                self.reply(401, {'error': 'Unauthorized'})
                return False
            return True

        def read_json(self, max_bytes):
            if self.headers.get('Transfer-Encoding'):
                self.reply(400, {'error': 'Use Content-Length'})
                return None
            try:
                length = int(self.headers.get('Content-Length', '0'))
            except ValueError:
                self.reply(400, {'error': 'Invalid Content-Length'})
                return None
            if not 2 <= length <= max_bytes:
                self.reply(413, {'error': 'Request body too large or empty'})
                return None
            if self.headers.get('Content-Type', '').split(';')[0] != 'application/json':
                self.reply(415, {'error': 'Expected application/json'})
                return None
            body = self.rfile.read(length)
            if len(body) != length:
                self.reply(400, {'error': 'Incomplete request'})
                return None
            return json.loads(body)

        def do_GET(self):
            if not self.authorized():
                return
            parsed = urlsplit(self.path)
            path = parsed.path
            if path == '/customizations' and customizations is not None:
                try:
                    return self.reply(200, customizations.snapshot())
                except (OSError, ValueError):
                    return self.reply(503, {'error': 'Customizations unavailable'})
            if path == '/postprocess' and postprocessor is not None:
                return self.reply(200, postprocessor.public_config(detect_ollama=True))
            if path == '/models' and store is not None:
                return self.reply(200, {'active_model': store.active_model(model_name), 'models': store.catalog()})
            if path == '/logs/stats' and corpus_logger is not None:
                return self.reply(200, corpus_logger.stats())
            if path == '/logs/export' and corpus_logger is not None:
                qs = parse_qs(parsed.query)
                since = (qs.get('since') or [None])[0]
                event_type = (qs.get('type') or [None])[0]
                limit_raw = (qs.get('limit') or [None])[0]
                limit = None
                if limit_raw is not None:
                    try:
                        limit = max(1, min(100000, int(limit_raw)))
                    except ValueError:
                        return self.reply(400, {'error': 'Invalid limit'})
                body = corpus_logger.export_ndjson(since=since, event_type=event_type, limit=limit)
                return self.reply_text(200, body, content_type='application/x-ndjson; charset=utf-8')
            if path != '/health':
                return self.reply(404, {'error': 'Not found'})
            payload = {'model': store.loaded if store else model_name,
                       'active_model': store.active_model(model_name) if store else model_name,
                       'ready': store.loaded is not None if store else True,
                       'corpus_logging': bool(corpus_logger and corpus_logger.enabled)}
            if postprocessor is not None:
                cfg = postprocessor.public_config(detect_ollama=False)
                payload['postprocess_provider'] = cfg['provider']
                payload['postprocess_ready'] = cfg['ai_configured']
            self.reply(200, payload)

        def do_PUT(self):
            if not self.authorized():
                return
            if self.path == '/postprocess' and postprocessor is not None:
                self.close_connection = True
                try:
                    data = self.read_json(MAX_CONFIG_BYTES)
                    if data is None:
                        return
                    return self.reply(200, postprocessor.update(data))
                except (ValueError, UnicodeError) as error:
                    return self.reply(400, {'error': str(error) or 'Invalid post-processing settings'})
                except (TimeoutError, ConnectionError):
                    return self.reply(408, {'error': 'Upload timed out'})
                except OSError:
                    return self.reply(503, {'error': 'Could not save post-processing settings'})
            if self.path == '/models/active' and store is not None:
                return self._set_active_model()
            if self.path != '/customizations' or customizations is None:
                return self.reply(404, {'error': 'Not found'})
            # A connection with an unread body cannot be reused safely.
            self.close_connection = True
            try:
                if self.headers.get('Transfer-Encoding'):
                    return self.reply(400, {'error': 'Use Content-Length'})
                length = int(self.headers.get('Content-Length', '0'))
                if not 2 <= length <= MAX_SETTINGS_BYTES:
                    return self.reply(413, {'error': 'Settings too large or empty'})
                if self.headers.get('Content-Type', '').split(';')[0] != 'application/json':
                    return self.reply(415, {'error': 'Expected application/json'})
                body = self.rfile.read(length)
                if len(body) != length:
                    return self.reply(400, {'error': 'Incomplete request'})
                snapshot = customizations.update(json.loads(body))
                self.reply(200, {'revision': snapshot['revision']})
            except (ValueError, UnicodeError):
                self.reply(400, {'error': 'Invalid desktop settings'})
            except (TimeoutError, ConnectionError):
                self.reply(408, {'error': 'Upload timed out'})
            except OSError:
                self.reply(503, {'error': 'Could not save customizations'})

        def _set_active_model(self):
            """Deliberately switch the model shared by every device."""
            self.close_connection = True
            try:
                data = self.read_json(4096)
                if data is None:
                    return
            except (ValueError, UnicodeError):
                return self.reply(400, {'error': 'Invalid JSON request'})
            except (TimeoutError, ConnectionError):
                return self.reply(408, {'error': 'Request timed out'})
            if not isinstance(data, dict) or not isinstance(data.get('model'), str):
                return self.reply(400, {'error': 'Expected {"model": "..."}'})
            model_id = data['model'].strip()
            try:
                # 400 rather than 404: clients read 404 as a server without this route.
                # prepare() rejects unknown or missing models before unloading the current one.
                loaded = store.prepare(model_id)
            except ValueError as error:
                return self.reply(400, {'error': str(error)})
            except Exception:
                logging.exception('Active model switch failed')
                return self.reply(503, {'error': 'Model preparation failed'})
            return self.reply(200, {'active_model': model_id, 'ready': True, 'loaded': loaded})

        def do_POST(self):
            if not self.authorized():
                return
            if self.path == '/logs/events' and corpus_logger is not None:
                self.close_connection = True
                try:
                    data = self.read_json(MAX_INGEST_BYTES)
                    if data is None:
                        return
                    return self.reply(200, corpus_logger.ingest_client_events(data))
                except (ValueError, UnicodeError) as error:
                    return self.reply(400, {'error': str(error) or 'Invalid log event payload'})
                except (TimeoutError, ConnectionError):
                    return self.reply(408, {'error': 'Upload timed out'})
                except OSError:
                    return self.reply(503, {'error': 'Could not save log events'})
            if self.path == '/postprocess/pull' and postprocessor is not None:
                self.close_connection = True
                try:
                    data = self.read_json(4096)
                    if data is None:
                        return
                    if not isinstance(data, dict) or not isinstance(data.get('model'), str):
                        return self.reply(400, {'error': 'Expected {"model": "..."}'})
                    postprocessor.pull_ollama_model(data['model'])
                    return self.reply(200, {'status': 'Requested', 'model': data['model'].strip()})
                except (ValueError, UnicodeError) as error:
                    return self.reply(400, {'error': str(error) or 'Invalid model name'})
                except (TimeoutError, ConnectionError):
                    return self.reply(408, {'error': 'Request timed out'})
            if self.path == '/postprocess' and postprocessor is not None:
                self.close_connection = True
                try:
                    data = self.read_json(MAX_POSTPROCESS_TEXT_BYTES)
                    if data is None:
                        return
                    if not isinstance(data, dict) or not isinstance(data.get('text'), str):
                        return self.reply(400, {'error': 'Expected {"text": "..."}'})
                    style = data.get('style')
                    before = data.get('before', '') if isinstance(data.get('before'), str) else ''
                    after = data.get('after', '') if isinstance(data.get('after'), str) else ''
                    vocabulary = None
                    if customizations is not None:
                        try:
                            vocabulary = customizations.snapshot().get('vocabulary')
                        except (OSError, ValueError):
                            pass
                    res = postprocessor.clean(
                        data['text'], vocabulary=vocabulary, style=style, before=before[:256], after=after[:256]
                    )
                    if data['text'].strip():
                        _safe_log('postprocess_retry', {
                            'endpoint': '/postprocess',
                            'source': (self.headers.get('X-Hex-Client') or 'client').strip()[:64],
                            'raw_text': data['text'],
                            'cleaned_text': res['text'],
                            'postprocessed': res['postprocessed'],
                            'backend': res['backend'],
                            'cleanup_model': res.get('model'),
                            'cleanup_style': res.get('style'),
                            'vocab_selected': res.get('vocab_selected') or None,
                            'custom_instructions': res.get('custom_instructions') or None,
                            'before': before[:160] or None,
                            'after': after[:160] or None,
                            'postprocess_ms': res['postprocess_ms'],
                            'error': res['error'],
                            'llm_rejected_output': res.get('rejected_output'),
                        })
                    return self.reply(200, res)
                except (ValueError, UnicodeError):
                    return self.reply(400, {'error': 'Invalid JSON request'})
                except (TimeoutError, ConnectionError):
                    return self.reply(408, {'error': 'Request timed out'})
            if self.path == '/prepare' and store is not None:
                if self.headers.get('Transfer-Encoding') or self.headers.get('Content-Length', '0') != '0':
                    self.close_connection = True
                    return self.reply(400, {'error': 'Prepare takes no audio or body'})
                started = time.perf_counter()
                try:
                    if postprocessor is not None:
                        postprocessor.warm_in_background()
                    # Resolve under the lock so a switch in progress cannot be undone.
                    with store.compute:
                        model_id = _resolve_model(self.headers.get('X-Hex-Model'), store, model_name)
                        loaded = store.prepare(model_id)
                    return self.reply(200, {'ready': True, 'model': model_id, 'loaded': loaded,
                                           'prepare_ms': round((time.perf_counter()-started)*1000)})
                except ValueError as error:
                    return self.reply(400, {'error': str(error)})
                except Exception:
                    logging.exception('Model preparation failed')
                    return self.reply(503, {'error': 'Model preparation failed'})
            if self.path.startswith('/models/') and self.path.endswith('/download') and store is not None:
                model_id = self.path.split('/')[2]
                try: store.definition(model_id)
                except ValueError: return self.reply(404, {'error': 'Unknown model'})
                def download():
                    try: store.download(model_id)
                    except Exception: logging.error('Model download failed: %s', model_id)
                threading.Thread(target=download, daemon=True).start()
                return self.reply(200, {'status': 'Requested'})
            if self.path.split('?', 1)[0] in ('/v1/audio/transcriptions', '/audio/transcriptions'):
                return self._handle_openai_transcription()
            if self.path != '/transcribe':
                self.close_connection = True
                return self.reply(404, {'error': 'Not found'})
            if self.headers.get('Transfer-Encoding'):
                self.close_connection = True
                return self.reply(400, {'error': 'Use Content-Length'})
            try:
                length = int(self.headers.get('Content-Length', '0'))
            except ValueError:
                self.close_connection = True
                return self.reply(400, {'error': 'Invalid Content-Length'})
            if not 44 <= length <= MAX_BYTES:
                self.close_connection = True
                return self.reply(413, {'error': 'Recording too large or empty'})
            if self.headers.get('Content-Type', '').split(';')[0] != 'audio/wav':
                self.close_connection = True
                return self.reply(415, {'error': 'Expected audio/wav'})
            if not gate.acquire(blocking=False):
                self.close_connection = True
                return self.reply(429, {'error': 'Already transcribing; try again'})
            try:
                started = time.perf_counter()
                data = self.rfile.read(length)
                if len(data) != length:
                    return self.reply(400, {'error': 'Incomplete request'})
                rms = validate_wav(data)
                audio_ms = wav_duration_ms(data)
                requested_model = self.headers.get('X-Hex-Model')
                transcript_style = self.headers.get('X-Hex-Transcript-Style')
                language = self.headers.get('X-Hex-Language')
                if store is None or rms < 0.001:
                    # Silence never loads a model, so report the shared one rather than the request.
                    model_id = _resolve_model(None if store else requested_model, store, model_name)
                    raw_text = '' if rms < 0.001 else transcribe(data)
                else:
                    with store.compute:
                        model_id = _resolve_model(requested_model, store, model_name)
                        raw_text = store(data, model_id, transcript_style=transcript_style, language=language)
                cust_snapshot = None
                if customizations is not None:
                    try:
                        cust_snapshot = customizations.snapshot()
                    except (OSError, ValueError):
                        pass  # Keep dictation available if the settings file needs attention.
                text = raw_text
                postprocess_flag = self.headers.get('X-Hex-Postprocess', '').strip().lower() in ('1', 'true', 'yes')
                postprocess_result = None
                before = ''
                after = ''
                if postprocess_flag and postprocessor is not None and raw_text:
                    style = self.headers.get('X-Hex-Postprocess-Style', '').strip().lower() or None
                    before = _decode_context_header(self.headers.get('X-Hex-Context-Before'))
                    after = _decode_context_header(self.headers.get('X-Hex-Context-After'))
                    vocabulary = cust_snapshot.get('vocabulary') if cust_snapshot else None
                    postprocess_result = postprocessor.clean(
                        raw_text, vocabulary=vocabulary, style=style, before=before, after=after
                    )
                    text = postprocess_result['text']
                server_ms = round((time.perf_counter()-started)*1000)
                transcription_id = uuid.uuid4().hex
                payload = {'text': text, 'model': model_id, 'server_ms': server_ms, 'transcription_id': transcription_id}
                if postprocess_result is not None:
                    payload['raw_text'] = raw_text
                    payload['postprocessed'] = postprocess_result['postprocessed']
                    payload['postprocess_backend'] = postprocess_result['backend']
                    payload['postprocess_ms'] = postprocess_result['postprocess_ms']
                    if postprocess_result['error']:
                        payload['postprocess_error'] = postprocess_result['error']
                if raw_text:
                    _safe_log('transcription', {
                        'transcription_id': transcription_id,
                        'endpoint': '/transcribe',
                        'source': (self.headers.get('X-Hex-Client') or 'android-hex-mobile').strip()[:64],
                        'asr_model': model_id,
                        'transcript_style': transcript_style,
                        'language': language,
                        'audio_ms': audio_ms,
                        'rms': round(rms, 4),
                        'raw_text': raw_text,
                        'cleaned_text': text,
                        'postprocessed': bool(postprocess_result and postprocess_result['postprocessed']),
                        'backend': postprocess_result['backend'] if postprocess_result else 'none',
                        'cleanup_model': postprocess_result.get('model') if postprocess_result else None,
                        'cleanup_style': postprocess_result.get('style') if postprocess_result else None,
                        'vocab_selected': (postprocess_result.get('vocab_selected') or None) if postprocess_result else None,
                        'custom_instructions': (postprocess_result.get('custom_instructions') or None) if postprocess_result else None,
                        'before': before[:160] or None,
                        'after': after[:160] or None,
                        'postprocess_ms': postprocess_result['postprocess_ms'] if postprocess_result else 0,
                        'server_ms': server_ms,
                        'error': postprocess_result['error'] if postprocess_result else None,
                        'llm_rejected_output': postprocess_result.get('rejected_output') if postprocess_result else None,
                    })
                client_rev = self.headers.get('X-Hex-Customizations-Revision', '').strip()
                if cust_snapshot is not None and (not client_rev or cust_snapshot.get('revision') != client_rev):
                    payload['customizations'] = cust_snapshot
                self.reply(200, payload, extra_headers={'X-Hex-Transcription-Id': transcription_id})
            except ValueError as error:
                self.reply(400, {'error': str(error)})
            except (TimeoutError, ConnectionError):
                self.reply(408, {'error': 'Upload timed out'})
            except Exception:
                logging.exception('Transcription engine failed')
                self.reply(500, {'error': 'Transcription failed'})
            finally:
                gate.release()

        def _handle_openai_transcription(self):
            """OpenAI-compatible POST /v1/audio/transcriptions for desktop Hex Remote Dictation."""
            if self.headers.get('Transfer-Encoding'):
                self.close_connection = True
                return self.reply(400, {'error': 'Use Content-Length'})
            try:
                length = int(self.headers.get('Content-Length', '0'))
            except ValueError:
                self.close_connection = True
                return self.reply(400, {'error': 'Invalid Content-Length'})
            if not 44 <= length <= MAX_OPENAI_BYTES:
                self.close_connection = True
                return self.reply(413, {'error': 'Recording too large or empty'})
            content_type = self.headers.get('Content-Type', '')
            if content_type.split(';', 1)[0].strip().lower() != 'multipart/form-data':
                self.close_connection = True
                return self.reply(415, {'error': 'Expected multipart/form-data'})
            if not gate.acquire(blocking=False):
                self.close_connection = True
                return self.reply(429, {'error': 'Already transcribing; try again'})
            try:
                started = time.perf_counter()
                body = self.rfile.read(length)
                if len(body) != length:
                    return self.reply(400, {'error': 'Incomplete request'})
                fields, files = parse_multipart_form_data(content_type, body)
                audio_data = files.get('file')
                if not audio_data:
                    return self.reply(400, {'error': 'Missing file field'})
                rms = validate_wav(audio_data, max_seconds=MAX_OPENAI_SECONDS)
                audio_ms = wav_duration_ms(audio_data)
                transcript_style = (
                    fields.get('transcript_style') or self.headers.get('X-Hex-Transcript-Style') or ''
                ).strip() or None
                language = (
                    fields.get('language') or self.headers.get('X-Hex-Language') or ''
                ).strip() or None
                if store is None or rms < 0.001:
                    resolved_model = _resolve_openai_model(fields.get('model'), store, model_name)
                    raw_text = '' if rms < 0.001 else transcribe(audio_data)
                else:
                    with store.compute:
                        resolved_model = _resolve_openai_model(fields.get('model'), store, model_name)
                        raw_text = store(
                            audio_data, resolved_model, transcript_style=transcript_style, language=language
                        )
                text = raw_text
                raw_pp = fields.get('postprocess')
                if raw_pp is None:
                    raw_pp = self.headers.get('X-Hex-Postprocess')
                postprocess_enabled = (
                    True if raw_pp is None else raw_pp.strip().lower() not in ('0', 'false', 'no', 'off')
                )
                before = ''
                after = ''
                prompt_terms = _extract_prompt_terms(fields.get('prompt', ''))
                postprocess_result = None
                if postprocess_enabled and postprocessor is not None and raw_text:
                    style = (
                        fields.get('postprocess_style')
                        or self.headers.get('X-Hex-Postprocess-Style')
                        or ''
                    ).strip().lower() or None
                    before = _decode_context_header(self.headers.get('X-Hex-Context-Before'))
                    after = _decode_context_header(self.headers.get('X-Hex-Context-After'))
                    vocabulary = []
                    if customizations is not None:
                        try:
                            synced_vocab = customizations.snapshot().get('vocabulary')
                            if isinstance(synced_vocab, list):
                                vocabulary.extend(synced_vocab)
                        except (OSError, ValueError):
                            pass
                    vocabulary.extend(prompt_terms)
                    postprocess_result = postprocessor.clean(
                        raw_text,
                        vocabulary=vocabulary or None,
                        style=style,
                        before=before,
                        after=after,
                    )
                    text = postprocess_result['text']
                server_ms = round((time.perf_counter() - started) * 1000)
                transcription_id = uuid.uuid4().hex
                if raw_text:
                    _safe_log('transcription', {
                        'transcription_id': transcription_id,
                        'endpoint': '/v1/audio/transcriptions',
                        'source': (self.headers.get('X-Hex-Client') or 'desktop-hex-openai').strip()[:64],
                        'asr_model': resolved_model,
                        'transcript_style': transcript_style,
                        'language': language,
                        'audio_ms': audio_ms,
                        'rms': round(rms, 4),
                        'raw_text': raw_text,
                        'cleaned_text': text,
                        'postprocessed': bool(postprocess_result and postprocess_result['postprocessed']),
                        'backend': postprocess_result['backend'] if postprocess_result else 'none',
                        'cleanup_model': postprocess_result.get('model') if postprocess_result else None,
                        'cleanup_style': postprocess_result.get('style') if postprocess_result else None,
                        'vocab_selected': (postprocess_result.get('vocab_selected') or None) if postprocess_result else None,
                        'prompt_terms': prompt_terms or None,
                        'custom_instructions': (postprocess_result.get('custom_instructions') or None) if postprocess_result else None,
                        'before': before[:160] or None,
                        'after': after[:160] or None,
                        'postprocess_ms': postprocess_result['postprocess_ms'] if postprocess_result else 0,
                        'server_ms': server_ms,
                        'error': postprocess_result['error'] if postprocess_result else None,
                        'llm_rejected_output': postprocess_result.get('rejected_output') if postprocess_result else None,
                    })
                response_format = (fields.get('response_format') or 'json').strip().lower()
                extra = {'X-Hex-Transcription-Id': transcription_id}
                if response_format == 'text':
                    return self.reply_text(200, text, extra_headers=extra)
                return self.reply(200, {'text': text}, extra_headers=extra)
            except ValueError as error:
                return self.reply(400, {'error': str(error)})
            except (TimeoutError, ConnectionError):
                return self.reply(408, {'error': 'Upload timed out'})
            except Exception:
                logging.exception('OpenAI transcription endpoint failed')
                return self.reply(500, {'error': 'Transcription failed'})
            finally:
                gate.release()

    return HexHTTPServer((host, port), Handler)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--host', default='127.0.0.1', choices=['127.0.0.1', '::1'])
    parser.add_argument('--port', type=int, default=8765)
    parser.add_argument('--model', default='parakeet_unified_en')
    parser.add_argument('--models-dir', type=Path, default=Path('models'))
    parser.add_argument('--backend', default='auto', choices=['auto','cpu','vulkan','cuda'])
    parser.add_argument('--token-file', type=Path, default=Path('.server-token'))
    parser.add_argument('--customizations-file', type=Path, default=Path('.desktop-customizations.json'))
    parser.add_argument('--postprocess-file', type=Path, default=Path('.postprocess.json'))
    parser.add_argument('--llm-provider', default=os.environ.get('HEX_LLM_PROVIDER'))
    parser.add_argument('--llm-url', default=os.environ.get('HEX_LLM_URL'))
    parser.add_argument('--llm-model', default=os.environ.get('HEX_LLM_MODEL'))
    parser.add_argument('--llm-api-key-file', type=Path, default=None)
    parser.add_argument('--llm-timeout', type=float, default=None)
    parser.add_argument('--bundled-cleanup', action='store_true',
                        help='Use the bundled local hex-cleanup-qwen GGUF runtime (no Ollama required).')
    parser.add_argument('--log-dir', type=Path, default=Path('logs'),
                        help='Directory for optional private JSONL transcription and correction logs.')
    parser.add_argument('--corpus-log', action='store_true',
                        default=os.environ.get('HEX_CORPUS_LOG', '').strip().lower() in ('1', 'true', 'yes'),
                        help='Opt in to private JSONL logging of transcripts and client corrections for fine-tuning.')
    args = parser.parse_args()
    if args.bundled_cleanup:
        if not args.llm_provider:
            args.llm_provider = 'bundled'
        if not args.llm_model:
            args.llm_model = 'hex-cleanup-qwen'
    if not args.token_file.exists():
        fd = os.open(args.token_file, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, 'w') as file:
            file.write(secrets.token_urlsafe(32))
    token = args.token_file.read_text().strip()
    if len(token) < 24:
        raise SystemExit('Server token must be at least 24 characters')
    llm_api_key = os.environ.get('HEX_LLM_API_KEY')
    if args.llm_api_key_file is not None:
        llm_api_key = args.llm_api_key_file.read_text(encoding='utf-8').strip()
    postprocessor = PostProcessor(
        args.postprocess_file,
        defaults={
            'provider': args.llm_provider,
            'base_url': args.llm_url,
            'model': args.llm_model,
            'api_key': llm_api_key,
            'timeout_s': args.llm_timeout,
        },
        models_dir=args.models_dir,
        backend=args.backend,
    )
    from model_store import ModelStore
    store = ModelStore(args.models_dir, args.backend)
    corpus_logger = CorpusLogger(args.log_dir, enabled=args.corpus_log)
    server = make_server(args.host, args.port, token, None, args.model, store,
                         CustomizationStore(args.customizations_file), postprocessor,
                         corpus_logger=corpus_logger)
    def prewarm():
        try:
            store.prepare(store.preferred(args.model))
        except Exception:
            logging.exception('Startup model preparation failed; retry from the app')
        postprocessor.warm_in_background()
    threading.Thread(target=prewarm, daemon=True).start()
    print(f'Hex server ready on {args.host}:{args.port}, model {args.model}, {args.backend}', flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        postprocessor.close()
        server.server_close()


if __name__ == '__main__':
    main()
