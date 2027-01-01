"""Pinned Hex-compatible GGUF catalog, atomic downloads and one resident model."""
import array
import hashlib
import io
import json
import logging
from pathlib import Path
import threading
import time
import urllib.request
import wave

COHERE_2_LANGUAGES = (
    'en', 'fr', 'de', 'it', 'es', 'pt', 'el', 'nl', 'pl', 'zh', 'ja', 'ko', 'vi', 'ar',
)
TRANSCRIPT_STYLES = ('clean', 'verbatim')

CATALOG = [
    dict(id='parakeet_unified_en', name='Parakeet Unified English', detail='English · streaming-capable model · GPU recommended', size=731357568, file='parakeet-unified-en-0.6b-Q8_0.gguf', repo='handy-computer/parakeet-unified-en-0.6b-gguf', revision='7e948f21b7bdbac698d3318db9d350f1096f3b6c', sha256='4b50b6dd862bf6e346929aaf4f5eaacec003bfa3f56462d6c874b41ef2f38795'),
    dict(id='cohere_transcribe_2', name='Cohere Transcribe 2.0', detail='14 languages · auto-detect · clean or verbatim · 2B', size=2352361856, file='cohere-transcribe-2.0-Q8_0.gguf', repo='handy-computer/cohere-transcribe-2.0-gguf', revision='c5ee570b152bafdede71a08da15a10526d889209', sha256='5541edf296d1c2eac72aa299d653ad750dc1161c8986e1a3df560c3f1507d9ca', long_form=True, transcript_styles=TRANSCRIPT_STYLES, auto_language=True),
    dict(id='cohere_transcribe_2_nano', name='Cohere Transcribe 2.0 Nano', detail='14 languages · auto-detect · clean or verbatim · compact 450M', size=527797280, file='cohere-transcribe-2.0-nano-Q8_0.gguf', repo='handy-computer/cohere-transcribe-2.0-nano-gguf', revision='e964315c3683c5c767418452ccce0819f455ac11', sha256='2afb16bce03e75f2c25aefc3dbc0eaba8734a98a6ddb3bba50147d6b6fcbcd89', long_form=True, transcript_styles=TRANSCRIPT_STYLES, auto_language=True),
    dict(id='cohere_transcribe', name='Cohere Transcribe (03-2026)', detail='14 languages · English selected for this build', size=2410655232, file='cohere-transcribe-03-2026-Q8_0.gguf', repo='handy-computer/cohere-transcribe-03-2026-gguf', revision='dfa4adebb64f3076b7b6b90b721275cc069cb421', sha256='931916663432fd895423a4291a8400221802b288967ca2d435fc5e3141c9e71e'),
    dict(id='parakeet_v3', name='Parakeet Multilingual', detail='Multilingual speech recognition', size=739508576, file='parakeet-tdt-0.6b-v3-Q8_0.gguf', repo='handy-computer/parakeet-tdt-0.6b-v3-gguf', revision='85ac09ea12fc4b1112fa76810059364bc6adc9de', sha256='5859f77944efcd8eafa23a6350731960b2b55b2203df51f319665c807d802cc7'),
    dict(id='whisper_turbo', name='Whisper Large v3 Turbo', detail='Multilingual · general dictation', size=886381824, file='whisper-large-v3-turbo-Q8_0.gguf', repo='handy-computer/whisper-large-v3-turbo-gguf', revision='d222c9f621c1128299248f2ded4d8a1820519780', sha256='d5e65f2b0828802ae2c231673d31982cebe3a778c95d9494a9f3efee6bd17448'),
    dict(id='qwen3', name='Qwen3 ASR', detail='Multilingual · 0.6B parameters', size=850423456, file='Qwen3-ASR-0.6B-Q8_0.gguf', repo='handy-computer/Qwen3-ASR-0.6B-gguf', revision='e4e16599b900eb0cb36e524514756bb92eb092b7', sha256='f081b2d5e23bd669d92cc331d722a8a0681943b8e6f34b48996fd5c319b5acd8'),
    dict(id='sensevoice', name='SenseVoice Small', detail='Compact multilingual model', size=252684608, file='SenseVoiceSmall-Q8_0.gguf', repo='handy-computer/SenseVoiceSmall-gguf', revision='4a08b8e900b38a977e32eb08d5d0697d6e72ba04', sha256='6c759ee4c9748c9b3f7a5a60ca74f0f7e685fb9d45d1378fce7cfd62f59adf29'),
]


class ModelStore:
    def __init__(self, directory, backend='auto'):
        self.directory = Path(directory); self.directory.mkdir(parents=True, exist_ok=True)
        self.backend = backend
        self.progress = {}
        self.lock = threading.Lock()
        self.engine = None; self.loaded = None
        self.loading = None  # Switch target while the previous model is already unloaded.
        self.session = None
        self.last_compute = 0
        self.compute = threading.RLock()
        self.state_file = self.directory / "active-model.json"

    def definition(self, model_id):
        for model in CATALOG:
            if model['id'] == model_id: return model
        raise ValueError('Unknown model')

    def path(self, model): return self.directory / model['file']

    def installed(self, model):
        path = self.path(model)
        return path.exists() and path.stat().st_size == model['size'] and path.with_suffix('.verified').exists()

    def catalog(self):
        return [dict(
            id=m['id'],
            name=m['name'],
            detail=m['detail'],
            bytes=m['size'],
            installed=self.installed(m),
            download=self.progress.get(m['id']),
            loaded=m['id'] == self.loaded,
            transcript_styles=list(m.get('transcript_styles', ())),
            auto_language=bool(m.get('auto_language', False)),
        ) for m in CATALOG]

    def download(self, model_id):
        model = self.definition(model_id)
        if self.installed(model): return
        if not self.lock.acquire(False): raise ValueError('Another model download is already running')
        try:
            self.progress[model_id] = 'Downloading'
            path = self.path(model); partial = path.with_suffix('.part')
            url = f"https://huggingface.co/{model['repo']}/resolve/{model['revision']}/{model['file']}"
            digest = hashlib.sha256(); count = 0
            with urllib.request.urlopen(url, timeout=60) as source, partial.open('wb') as target:
                while chunk := source.read(1024*1024):
                    count += len(chunk)
                    if count > model['size']: raise ValueError('Model exceeds expected size')
                    target.write(chunk); digest.update(chunk)
                    self.progress[model_id] = f'Downloading {count * 100 // model["size"]}%'
            if count != model['size'] or digest.hexdigest() != model['sha256']: raise ValueError('Model checksum mismatch')
            partial.replace(path); path.with_suffix('.verified').write_text(model['sha256'])
            self.progress[model_id] = None
        except Exception:
            self.progress[model_id] = 'Download failed; tap to retry'
            raise
        finally:
            self.lock.release()

    def preferred(self, fallback):
        try:
            model_id = json.loads(self.state_file.read_text())["model"]
            return model_id if self.installed(self.definition(model_id)) else fallback
        except (OSError, ValueError, KeyError, TypeError):
            return fallback

    def active_model(self, fallback):
        """The one model every device shares: resident, being loaded, or last persisted.

        Reads never block on inference. Callers about to load or run the result must hold
        `compute` across both steps, or a concurrent switch could be undone.
        """
        return self.loaded or self.loading or self.preferred(fallback)

    def _run_kwargs(self, model, transcript_style=None, language=None):
        if language in (None, ''):
            lang = 'en'
        elif language == 'auto':
            lang = None if model.get('auto_language') else 'en'
        elif language == 'en':
            lang = 'en'
        elif model.get('auto_language') and language in COHERE_2_LANGUAGES:
            lang = language
        else:
            raise ValueError('Unsupported language')
        kwargs = {'language': lang, 'timestamps': 'none'}
        if transcript_style not in (None, ''):
            if transcript_style not in TRANSCRIPT_STYLES:
                raise ValueError('Unsupported transcript style')
            if transcript_style in model.get('transcript_styles', ()):
                kwargs['transcript_style'] = transcript_style
        return kwargs

    IDLE_WARMUP_SECONDS = 15.0

    def prepare(self, model_id, warmup_if_idle=True):
        """Serialize with inference. Retain weights, GPU buffers and a reusable session."""
        with self.compute:
            model = self.definition(model_id)
            if self.loaded == model_id and self.session is not None:
                if warmup_if_idle and time.monotonic() - self.last_compute > self.IDLE_WARMUP_SECONDS:
                    try:
                        self.session.run(array.array('f', [0.0]) * 16000, **self._run_kwargs(model))
                        self.last_compute = time.monotonic()
                        return False
                    except Exception:
                        logging.warning('Idle warmup failed for %s; reloading session', model_id, exc_info=True)
                        self.close()
                else:
                    return False
            if not self.installed(model):
                raise ValueError('Download this model first')
            import transcribe_cpp
            self.loading = model_id
            try:
                self.close()
                self.engine = transcribe_cpp.Model(str(self.path(model)), backend=self.backend)
                self.session = self.engine.session()
                # Exercise the kernels before the first recording arrives. Never use user audio.
                self.session.run(array.array('f', [0.0]) * 16000, **self._run_kwargs(model))
                self.last_compute = time.monotonic()
                self.loaded = model_id
                temporary = self.state_file.with_suffix('.tmp')
                temporary.write_text(json.dumps({'model': model_id}))
                temporary.replace(self.state_file)
                return True
            except Exception:
                self.close()
                raise
            finally:
                self.loading = None

    def close(self):
        with self.compute:
            session, engine = self.session, self.engine
            self.session = None
            self.engine = None
            self.loaded = None
            if session is not None:
                try:
                    session.close()
                except Exception:
                    logging.warning('Failed to close transcription session cleanly', exc_info=True)
            if engine is not None:
                try:
                    engine.close()
                except Exception:
                    logging.warning('Failed to close transcription engine cleanly', exc_info=True)

    def _run_audio(self, model, floats, kwargs):
        if model.get('long_form'):
            return self.session.run(floats, **kwargs).text.strip()
        chunks = []
        # Each batch run replaces the result; no user audio/transcript is used as a prompt.
        for offset in range(0, len(floats), 30 * 16000):
            result = self.session.run(floats[offset:offset + 30 * 16000], **kwargs)
            chunks.append(result.text.strip())
        return ' '.join(chunks).strip()

    def __call__(self, data, model_id, transcript_style=None, language=None):
        with self.compute:
            model = self.definition(model_id)
            kwargs = self._run_kwargs(model, transcript_style=transcript_style, language=language)
            reloaded = self.prepare(model_id, warmup_if_idle=False)
            with wave.open(io.BytesIO(data)) as audio:
                pcm = array.array('h', audio.readframes(audio.getnframes()))
            floats = array.array('f', (sample / 32768 for sample in pcm))
            try:
                text = self._run_audio(model, floats, kwargs)
            except Exception:
                if reloaded:
                    self.close()
                    raise
                logging.warning(
                    'Transcription run failed on warm session for %s; reloading and retrying once',
                    model_id,
                    exc_info=True,
                )
                self.close()
                try:
                    self.prepare(model_id)
                    text = self._run_audio(model, floats, kwargs)
                except Exception:
                    self.close()
                    raise
            self.last_compute = time.monotonic()
            return text
