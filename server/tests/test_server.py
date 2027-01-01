import http.client
import io
from pathlib import Path
import struct
import sys
import threading
import unittest
import wave
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from hex_server import make_server, validate_wav, MAX_BYTES
from model_store import ModelStore, CATALOG
import tempfile
from unittest.mock import patch, MagicMock
from types import SimpleNamespace


def wav(level=0, rate=16000, frames=1600):
    out = io.BytesIO()
    with wave.open(out, 'wb') as f:
        f.setnchannels(1); f.setsampwidth(2); f.setframerate(rate)
        f.writeframes(struct.pack('<h', level) * frames)
    return out.getvalue()


class ServerTests(unittest.TestCase):
    def setUp(self):
        self.calls = []
        self.server = make_server('127.0.0.1', 0, 'test-only', lambda data: self.calls.append(data) or 'Hello world.', 'test')
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self):
        self.server.shutdown(); self.server.server_close(); self.thread.join()

    def request(self, body=None, auth='test-only', **headers):
        c = http.client.HTTPConnection(*self.server.server_address)
        c.request('GET' if body is None else 'POST', '/health' if body is None else '/transcribe', body,
                  {'Authorization': 'Bearer ' + auth, 'Content-Type': 'audio/wav', **headers})
        r = c.getresponse(); status, data = r.status, r.read(); c.close()
        return status, data

    def test_auth(self):
        self.assertEqual(self.request(auth='wrong')[0], 401)
        self.assertEqual(self.request()[0], 200)

    def test_silence_is_not_hallucinated(self):
        self.assertIn(b'"text": ""', self.request(wav())[1]); self.assertEqual(self.calls, [])

    def test_audio_reaches_engine(self):
        status, data = self.request(wav(1000)); self.assertEqual(status, 200)
        self.assertIn(b'Hello world.', data); self.assertEqual(len(self.calls), 1)

    def test_invalid_and_oversized(self):
        self.assertEqual(self.request(b'bad' * 100)[0], 400)
        self.assertEqual(self.request(wav(), **{'Content-Length': str(MAX_BYTES + 1)})[0], 413)
        self.assertEqual(self.request(wav(rate=8000))[0], 400)

    def test_reject_truncated_wav(self):
        with self.assertRaises(ValueError): validate_wav(wav()[:-20])


class ModelStoreTests(unittest.TestCase):
    def test_only_verified_models_are_installed(self):
        with tempfile.TemporaryDirectory() as directory:
            store=ModelStore(directory)
            catalog = store.catalog()
            self.assertEqual(len(catalog), 8)
            self.assertTrue(all(not m['installed'] for m in catalog))
            by_id = {m['id']: m for m in catalog}
            for model_id in ('cohere_transcribe_2', 'cohere_transcribe_2_nano'):
                self.assertIn(model_id, by_id)
                self.assertEqual(by_id[model_id]['transcript_styles'], ['clean', 'verbatim'])
                self.assertTrue(by_id[model_id]['auto_language'])
            self.assertEqual(by_id['parakeet_unified_en']['transcript_styles'], [])
            self.assertFalse(by_id['parakeet_unified_en']['auto_language'])
            self.assertEqual(by_id['cohere_transcribe']['transcript_styles'], [])
            self.assertFalse(by_id['cohere_transcribe']['auto_language'])
            with self.assertRaises(ValueError): store.definition('../other')

    def test_checksum_failure_never_installs_partial_weights(self):
        with tempfile.TemporaryDirectory() as directory:
            store=ModelStore(directory)
            with patch('urllib.request.urlopen', return_value=io.BytesIO(b'invalid model')):
                with self.assertRaises(ValueError): store.download('parakeet_unified_en')
            self.assertFalse(store.installed(CATALOG[0]))
            self.assertIn('failed',store.progress['parakeet_unified_en'])


class PreparationTests(unittest.TestCase):
    def test_reuses_session_and_closes_before_switch(self):
        with tempfile.TemporaryDirectory() as directory:
            store = ModelStore(directory)
            engines = []
            def make_model(*args, **kwargs):
                engine = MagicMock()
                engine.session.return_value.run.return_value.text = 'fresh result'
                engines.append(engine)
                return engine
            with patch.dict(sys.modules, {'transcribe_cpp': SimpleNamespace(Model=make_model)}), patch.object(store, 'installed', return_value=True):
                self.assertTrue(store.prepare('parakeet_unified_en'))
                self.assertFalse(store.prepare('parakeet_unified_en'))
                self.assertEqual(store(wav(1000), 'parakeet_unified_en'), 'fresh result')
                self.assertEqual(store(wav(1000), 'parakeet_unified_en'), 'fresh result')
                self.assertEqual(len(engines), 1)
                self.assertEqual(engines[0].session.call_count, 1)
                self.assertEqual(engines[0].session.return_value.run.call_count, 3)
                store.last_compute -= 61
                store.prepare('parakeet_unified_en')
                self.assertEqual(engines[0].session.return_value.run.call_count, 4)
                self.assertEqual(len(engines), 1)
                store.prepare('cohere_transcribe')
                engines[0].session.return_value.close.assert_called_once()
                engines[0].close.assert_called_once()
                self.assertEqual(store.preferred('parakeet_unified_en'), 'cohere_transcribe')
                store.close()

    def test_failed_preparation_is_retryable(self):
        with tempfile.TemporaryDirectory() as directory:
            store = ModelStore(directory)
            engine = MagicMock()
            engine.session.return_value.run.side_effect = RuntimeError('GPU not ready')
            with patch.dict(sys.modules, {'transcribe_cpp': SimpleNamespace(Model=lambda *a, **kw: engine)}), patch.object(store, 'installed', return_value=True):
                with self.assertRaises(RuntimeError): store.prepare('parakeet_unified_en')
                self.assertIsNone(store.loaded)
                self.assertIsNone(store.session)
                engine.session.return_value.run.side_effect = None
                self.assertTrue(store.prepare('parakeet_unified_en'))
                store.close()

    def test_idle_warmup_failure_reloads_dead_session(self):
        with tempfile.TemporaryDirectory() as directory:
            store = ModelStore(directory)
            engines = []
            def make_model(*args, **kwargs):
                engine = MagicMock()
                engine.session.return_value.run.return_value.text = 'recovered'
                engines.append(engine)
                return engine
            with patch.dict(sys.modules, {'transcribe_cpp': SimpleNamespace(Model=make_model)}), patch.object(store, 'installed', return_value=True):
                self.assertTrue(store.prepare('cohere_transcribe_2'))
                # Simulate GPU driver reload invalidating the warm session on >60s idle warmup.
                engines[0].session.return_value.run.side_effect = RuntimeError('out of memory (status 7)')
                engines[0].session.return_value.close.side_effect = RuntimeError('device lost')
                store.last_compute -= 61
                self.assertTrue(store.prepare('cohere_transcribe_2'))
                self.assertEqual(len(engines), 2)
                self.assertEqual(store.loaded, 'cohere_transcribe_2')
                self.assertEqual(store(wav(1000), 'cohere_transcribe_2'), 'recovered')
                store.close()

    def test_warm_transcription_failure_reloads_and_retries_once(self):
        with tempfile.TemporaryDirectory() as directory:
            store = ModelStore(directory)
            engines = []
            def make_model(*args, **kwargs):
                engine = MagicMock()
                engine.session.return_value.run.return_value.text = 'retried ok'
                engines.append(engine)
                return engine
            with patch.dict(sys.modules, {'transcribe_cpp': SimpleNamespace(Model=make_model)}), patch.object(store, 'installed', return_value=True):
                self.assertTrue(store.prepare('cohere_transcribe_2'))
                engines[0].session.return_value.run.side_effect = RuntimeError('out of memory (status 7)')
                self.assertEqual(store(wav(1000), 'cohere_transcribe_2'), 'retried ok')
                self.assertEqual(len(engines), 2)
                self.assertEqual(store.loaded, 'cohere_transcribe_2')

                # If reload + retry also fails, session must be cleared rather than left wedged.
                engines[1].session.return_value.run.side_effect = RuntimeError('still dead')
                with patch.dict(sys.modules, {'transcribe_cpp': SimpleNamespace(Model=lambda *a, **kw: engines[1])}):
                    with self.assertRaises(RuntimeError):
                        store(wav(1000), 'cohere_transcribe_2')
                self.assertIsNone(store.loaded)
                self.assertIsNone(store.session)

    def test_bundled_cleanup_respawns_on_timeout(self):
        from cleanup_runtime import BundledCleanupRuntime
        with tempfile.TemporaryDirectory() as directory:
            rt = BundledCleanupRuntime(models_dir=directory, backend='vulkan', server_root=Path(directory))
            started_ports = []
            def fake_ensure_started(model_id, timeout_s=35.0):
                port = 61000 + len(started_ports)
                started_ports.append(port)
                rt._port = port
                rt._loaded_id = model_id
                rt._proc = MagicMock()
                rt._proc.poll.return_value = None
                return port

            conn_first = MagicMock()
            conn_first.request.side_effect = TimeoutError('timed out')
            conn_second = MagicMock()
            resp = MagicMock()
            resp.status = 200
            resp.will_close = False
            resp.read.return_value = b'{"choices":[{"message":{"content":"Cleaned text."}}]}'
            conn_second.getresponse.return_value = resp

            with patch.object(rt, 'ensure_started', side_effect=fake_ensure_started), \
                 patch('cleanup_runtime.http.client.HTTPConnection', side_effect=[conn_first, conn_second]):
                result = rt.chat('hex-cleanup-qwen', 'sys', 'raw', max_tokens=64, timeout_s=5.0)
            self.assertEqual(result, 'Cleaned text.')
            self.assertEqual(len(started_ports), 2)
            # Uses Connection: close to avoid cpp-httplib's 5s keep-alive WinError 10053 aborts.
            _, kwargs = conn_second.request.call_args
            self.assertEqual(kwargs['headers']['Connection'], 'close')
            rt.close()

    def test_transcribe_skips_synchronous_idle_warmup_while_prepare_wakes_after_15s(self):
        with tempfile.TemporaryDirectory() as directory:
            store = ModelStore(directory)
            engine = MagicMock()
            engine.session.return_value.run.return_value.text = 'fast words'
            with patch.dict(sys.modules, {'transcribe_cpp': SimpleNamespace(Model=lambda *a, **kw: engine)}), patch.object(store, 'installed', return_value=True):
                self.assertTrue(store.prepare('cohere_transcribe_2'))
                self.assertEqual(engine.session.return_value.run.call_count, 1)  # initial load warmup
                # After >15s idle, /transcribe goes straight to real audio without an extra silence pass.
                store.last_compute -= 90
                self.assertEqual(store(wav(1000), 'cohere_transcribe_2'), 'fast words')
                self.assertEqual(engine.session.return_value.run.call_count, 2)
                # Explicit /prepare after >15s idle does wake the GPU.
                store.last_compute -= 20
                self.assertFalse(store.prepare('cohere_transcribe_2'))
                self.assertEqual(engine.session.return_value.run.call_count, 3)
                store.close()

    def test_bundled_cleanup_prefers_cuda_over_vulkan_even_with_vulkan_backend(self):
        from cleanup_runtime import BundledCleanupRuntime
        with tempfile.TemporaryDirectory() as directory:
            rt = BundledCleanupRuntime(models_dir=directory, backend='vulkan', server_root=Path(directory))
            fake_out = (
                'Available devices:\n'
                '  CUDA0: NVIDIA GeForce RTX 4060 Laptop GPU (8187 MiB, 7300 MiB free)\n'
                '  Vulkan0: Intel(R) UHD Graphics (8042 MiB, 7384 MiB free)\n'
                '  Vulkan1: NVIDIA GeForce RTX 4060 Laptop GPU (7956 MiB, 7188 MiB free)\n'
            )
            fake_proc = SimpleNamespace(stdout=fake_out, returncode=0)
            with patch('cleanup_runtime.subprocess.run', return_value=fake_proc) as run_mock:
                self.assertEqual(rt._preferred_gpu_device(Path(directory) / 'llama-server.exe'), 'CUDA0')
                self.assertEqual(rt._preferred_gpu_device(Path(directory) / 'llama-server.exe'), 'CUDA0')
                run_mock.assert_called_once()
            rt.close()

    def test_bundled_cleanup_prefers_discrete_vulkan_device(self):
        from cleanup_runtime import BundledCleanupRuntime
        with tempfile.TemporaryDirectory() as directory:
            rt = BundledCleanupRuntime(models_dir=directory, backend='vulkan', server_root=Path(directory))
            fake_out = (
                'Available devices:\n'
                '  Vulkan0: Intel(R) UHD Graphics (8042 MiB, 7384 MiB free)\n'
                '  Vulkan1: NVIDIA GeForce RTX 4060 Laptop GPU (7956 MiB, 7188 MiB free)\n'
            )
            fake_proc = SimpleNamespace(stdout=fake_out, returncode=0)
            with patch('cleanup_runtime.subprocess.run', return_value=fake_proc):
                self.assertEqual(rt._preferred_gpu_device(Path(directory) / 'llama-server.exe'), 'Vulkan1')
            rt.close()

        with tempfile.TemporaryDirectory() as directory:
            rt_igpu = BundledCleanupRuntime(models_dir=directory, backend='auto', server_root=Path(directory))
            fake_out = (
                'Available devices:\n'
                '  Vulkan0: Intel(R) UHD Graphics (8042 MiB, 7384 MiB free)\n'
            )
            fake_proc = SimpleNamespace(stdout=fake_out, returncode=0)
            with patch('cleanup_runtime.subprocess.run', return_value=fake_proc):
                self.assertEqual(rt_igpu._preferred_gpu_device(Path(directory) / 'llama-server.exe'), 'Vulkan0')
            rt_igpu.close()

    def test_bundled_cleanup_returns_none_for_cpu_backend(self):
        from cleanup_runtime import BundledCleanupRuntime
        with tempfile.TemporaryDirectory() as directory:
            rt = BundledCleanupRuntime(models_dir=directory, backend='cpu', server_root=Path(directory))
            with patch('cleanup_runtime.subprocess.run') as run_mock:
                self.assertIsNone(rt._preferred_gpu_device(Path(directory) / 'llama-server.exe'))
                run_mock.assert_not_called()
            rt.close()

    def test_authenticated_prepare_endpoint_and_readiness(self):
        store = MagicMock(); store.loaded = None; store.prepare.return_value = True
        store.active_model.return_value = 'parakeet_unified_en'
        server = make_server('127.0.0.1', 0, 'test-only', None, 'parakeet_unified_en', store)
        thread = threading.Thread(target=server.serve_forever, daemon=True); thread.start()
        try:
            for token, expected in [('wrong', 401), ('test-only', 200)]:
                c = http.client.HTTPConnection(*server.server_address)
                c.request('POST', '/prepare', headers={'Authorization':'Bearer '+token, 'X-Hex-Model':'parakeet_unified_en'})
                r = c.getresponse(); self.assertEqual(r.status, expected); r.read(); c.close()
            store.prepare.assert_called_once_with('parakeet_unified_en')
            c = http.client.HTTPConnection(*server.server_address)
            c.request('GET','/health',headers={'Authorization':'Bearer test-only'})
            r = c.getresponse(); self.assertIn(b'"ready": false', r.read()); c.close()
        finally:
            server.shutdown(); server.server_close(); thread.join()


class CohereV2Tests(unittest.TestCase):
    def test_long_form_style_and_auto_language_behavior(self):
        with tempfile.TemporaryDirectory() as directory:
            store = ModelStore(directory)
            engines = []
            def make_model(*args, **kwargs):
                engine = MagicMock()
                engine.session.return_value.run.return_value.text = 'clean words'
                engines.append(engine)
                return engine
            long_audio = wav(1000, frames=16000 * 40)
            with patch.dict(sys.modules, {'transcribe_cpp': SimpleNamespace(Model=make_model)}), patch.object(store, 'installed', return_value=True):
                # Cohere 2.0 passes full 40s audio in one call, with clean style and auto language -> None.
                self.assertEqual(store(long_audio, 'cohere_transcribe_2', transcript_style='clean', language='auto'), 'clean words')
                run = engines[0].session.return_value.run
                self.assertEqual(run.call_count, 2)  # 1 warmup + 1 full-length inference call
                warmup_args, warmup_kwargs = run.call_args_list[0]
                self.assertEqual(warmup_kwargs, {'language': 'en', 'timestamps': 'none'})
                infer_args, infer_kwargs = run.call_args_list[1]
                self.assertEqual(len(infer_args[0]), 16000 * 40)
                self.assertEqual(infer_kwargs, {'language': None, 'timestamps': 'none', 'transcript_style': 'clean'})

                # Cohere 2.0 Nano supports verbatim style and explicit language in one call.
                self.assertEqual(store(long_audio, 'cohere_transcribe_2_nano', transcript_style='verbatim', language='fr'), 'clean words')
                nano_run = engines[1].session.return_value.run
                self.assertEqual(nano_run.call_count, 2)
                self.assertEqual(len(nano_run.call_args_list[1].args[0]), 16000 * 40)
                self.assertEqual(nano_run.call_args_list[1].kwargs, {'language': 'fr', 'timestamps': 'none', 'transcript_style': 'verbatim'})

                # Existing models keep 30s chunking, ignore transcript_style, and fall back auto -> en.
                self.assertEqual(store(long_audio, 'parakeet_unified_en', transcript_style='clean', language='auto'), 'clean words clean words')
                parakeet_run = engines[2].session.return_value.run
                self.assertEqual(parakeet_run.call_count, 3)  # 1 warmup + 2 chunks (30s + 10s)
                self.assertEqual(len(parakeet_run.call_args_list[1].args[0]), 16000 * 30)
                self.assertEqual(len(parakeet_run.call_args_list[2].args[0]), 16000 * 10)
                self.assertEqual(parakeet_run.call_args_list[1].kwargs, {'language': 'en', 'timestamps': 'none'})
                store.close()

    def test_http_headers_and_models_catalog_for_cohere_v2(self):
        import json as json_mod
        with tempfile.TemporaryDirectory() as directory:
            store = ModelStore(directory)
            engine = MagicMock()
            engine.session.return_value.run.return_value.text = 'hello there'
            server = make_server('127.0.0.1', 0, 'test-only', None, 'parakeet_unified_en', store)
            thread = threading.Thread(target=server.serve_forever, daemon=True); thread.start()
            try:
                c = http.client.HTTPConnection(*server.server_address)
                c.request('GET', '/models', headers={'Authorization': 'Bearer test-only'})
                r = c.getresponse(); body = json_mod.loads(r.read()); c.close()
                self.assertEqual(r.status, 200)
                ids = [m['id'] for m in body['models']]
                self.assertIn('cohere_transcribe_2', ids)
                self.assertIn('cohere_transcribe_2_nano', ids)

                with patch.dict(sys.modules, {'transcribe_cpp': SimpleNamespace(Model=lambda *a, **kw: engine)}), patch.object(store, 'installed', return_value=True):
                    c = http.client.HTTPConnection(*server.server_address)
                    c.request('POST', '/transcribe', wav(1000), {
                        'Authorization': 'Bearer test-only',
                        'Content-Type': 'audio/wav',
                        'X-Hex-Model': 'cohere_transcribe_2_nano',
                        'X-Hex-Transcript-Style': 'clean',
                        'X-Hex-Language': 'auto',
                    })
                    r = c.getresponse(); payload = json_mod.loads(r.read()); c.close()
                    self.assertEqual(r.status, 200)
                    self.assertEqual(payload['text'], 'hello there')
                    self.assertEqual(
                        engine.session.return_value.run.call_args.kwargs,
                        {'language': None, 'timestamps': 'none', 'transcript_style': 'clean'},
                    )

                    # Invalid style and invalid language fail cleanly with 400.
                    for bad_headers in (
                        {'X-Hex-Transcript-Style': 'invalid'},
                        {'X-Hex-Language': 'klingon'},
                    ):
                        c = http.client.HTTPConnection(*server.server_address)
                        c.request('POST', '/transcribe', wav(1000), {
                            'Authorization': 'Bearer test-only',
                            'Content-Type': 'audio/wav',
                            'X-Hex-Model': 'cohere_transcribe_2',
                            **bad_headers,
                        })
                        r = c.getresponse(); r.read(); c.close()
                        self.assertEqual(r.status, 400)
                    store.close()
            finally:
                server.shutdown(); server.server_close(); thread.join()


class OpenAITranscriptionsTests(unittest.TestCase):
    @staticmethod
    def _multipart(fields, file_bytes=None, filename='audio.wav', boundary='----HexTestBoundary'):
        chunks = []
        for key, value in fields.items():
            chunks.append(
                f'--{boundary}\r\n'
                f'Content-Disposition: form-data; name="{key}"\r\n\r\n'
                f'{value}\r\n'.encode('utf-8')
            )
        if file_bytes is not None:
            chunks.append(
                f'--{boundary}\r\n'
                f'Content-Disposition: form-data; name="file"; filename="{filename}"\r\n'
                f'Content-Type: audio/wav\r\n\r\n'.encode('utf-8')
                + file_bytes
                + b'\r\n'
            )
        chunks.append(f'--{boundary}--\r\n'.encode('utf-8'))
        return f'multipart/form-data; boundary={boundary}', b''.join(chunks)

    def test_openai_endpoint_transcribes_and_postprocesses_by_default(self):
        import json as json_mod
        calls = []
        pp = MagicMock()
        pp.clean.return_value = {
            'text': 'Cleaned Qwen output.',
            'raw_text': 'um cleaned coin output',
            'postprocessed': True,
            'backend': 'bundled',
            'postprocess_ms': 120,
            'error': None,
        }
        cust = MagicMock()
        cust.snapshot.return_value = {
            'revision': 'rev1',
            'vocabulary': [{'term': 'Qwen', 'sounds_like': ['coin']}],
        }
        server = make_server(
            '127.0.0.1', 0, 'secret-token',
            lambda data: calls.append(data) or 'um cleaned coin output',
            'cohere_transcribe_2',
            customizations=cust,
            postprocessor=pp,
        )
        thread = threading.Thread(target=server.serve_forever, daemon=True); thread.start()
        try:
            ct, body = self._multipart(
                {'model': 'default', 'prompt': 'Tailscale\nGodseye'},
                file_bytes=wav(1000),
            )
            c = http.client.HTTPConnection(*server.server_address)
            c.request('POST', '/v1/audio/transcriptions', body, {
                'Authorization': 'Bearer secret-token',
                'Content-Type': ct,
            })
            r = c.getresponse(); payload = json_mod.loads(r.read()); c.close()
            self.assertEqual(r.status, 200)
            self.assertEqual(payload, {'text': 'Cleaned Qwen output.'})
            self.assertEqual(len(calls), 1)
            pp.clean.assert_called_once()
            clean_args, clean_kwargs = pp.clean.call_args
            self.assertEqual(clean_args[0], 'um cleaned coin output')
            self.assertEqual(
                clean_kwargs['vocabulary'],
                [{'term': 'Qwen', 'sounds_like': ['coin']}, 'Tailscale', 'Godseye'],
            )

            # Opting out of postprocess returns raw ASR text directly, and /audio/transcriptions alias works.
            pp.clean.reset_mock()
            ct2, body2 = self._multipart(
                {'model': 'whisper-1', 'postprocess': 'false', 'response_format': 'text'},
                file_bytes=wav(1000),
            )
            c = http.client.HTTPConnection(*server.server_address)
            c.request('POST', '/audio/transcriptions', body2, {
                'Authorization': 'Bearer secret-token',
                'Content-Type': ct2,
            })
            r = c.getresponse(); raw_resp = r.read().decode('utf-8'); c.close()
            self.assertEqual(r.status, 200)
            self.assertEqual(raw_resp, 'um cleaned coin output')
            pp.clean.assert_not_called()

            # Silence skips ASR and postprocessing cleanly (also test unquoted Content-Disposition tokens).
            ct3 = 'multipart/form-data; boundary=UnquotedBoundary'
            body3 = (
                b'--UnquotedBoundary\r\n'
                b'Content-Disposition: form-data; name=model\r\n\r\n'
                b'default\r\n'
                b'--UnquotedBoundary\r\n'
                b'Content-Disposition: form-data; name=file; filename=audio.wav\r\n'
                b'Content-Type: audio/wav\r\n\r\n'
                + wav(0)
                + b'\r\n--UnquotedBoundary--\r\n'
            )
            c = http.client.HTTPConnection(*server.server_address)
            c.request('POST', '/v1/audio/transcriptions', body3, {
                'Authorization': 'Bearer secret-token',
                'Content-Type': ct3,
            })
            r = c.getresponse(); silent_payload = json_mod.loads(r.read()); c.close()
            self.assertEqual(r.status, 200)
            self.assertEqual(silent_payload, {'text': ''})
            self.assertEqual(len(calls), 2)
        finally:
            server.shutdown(); server.server_close(); thread.join()

    def test_openai_endpoint_model_resolution_and_validation(self):
        import json as json_mod
        with tempfile.TemporaryDirectory() as directory:
            store = ModelStore(directory)
            engine = MagicMock()
            engine.session.return_value.run.return_value.text = 'remote desktop ok'
            server = make_server('127.0.0.1', 0, 'secret-token', None, 'parakeet_unified_en', store)
            thread = threading.Thread(target=server.serve_forever, daemon=True); thread.start()
            try:
                with patch.dict(sys.modules, {'transcribe_cpp': SimpleNamespace(Model=lambda *a, **kw: engine)}), patch.object(store, 'installed', return_value=True):
                    # Explicit Hex model ID is used directly.
                    ct, body = self._multipart({'model': 'cohere_transcribe_2', 'language': 'auto'}, file_bytes=wav(1000))
                    c = http.client.HTTPConnection(*server.server_address)
                    c.request('POST', '/v1/audio/transcriptions', body, {
                        'Authorization': 'Bearer secret-token',
                        'Content-Type': ct,
                    })
                    r = c.getresponse(); payload = json_mod.loads(r.read()); c.close()
                    self.assertEqual(r.status, 200)
                    self.assertEqual(payload['text'], 'remote desktop ok')
                    self.assertEqual(store.loaded, 'cohere_transcribe_2')

                    # Placeholder OpenAI model name reuses the loaded model instead of failing.
                    ct2, body2 = self._multipart({'model': 'gpt-4o-transcribe'}, file_bytes=wav(1000))
                    c = http.client.HTTPConnection(*server.server_address)
                    c.request('POST', '/v1/audio/transcriptions', body2, {
                        'Authorization': 'Bearer secret-token',
                        'Content-Type': ct2,
                    })
                    r = c.getresponse(); payload2 = json_mod.loads(r.read()); c.close()
                    self.assertEqual(r.status, 200)
                    self.assertEqual(payload2['text'], 'remote desktop ok')
                    self.assertEqual(store.loaded, 'cohere_transcribe_2')

                # Auth, Content-Type, and missing file validation.
                ct_nofile, body_nofile = self._multipart({'model': 'default'}, file_bytes=None)
                for path, hdrs, req_body, expected in (
                    ('/v1/audio/transcriptions', {'Authorization': 'Bearer wrong', 'Content-Type': ct}, body, 401),
                    ('/v1/audio/transcriptions', {'Authorization': 'Bearer secret-token', 'Content-Type': 'application/json'}, b'{"x":1}' * 10, 415),
                    ('/v1/audio/transcriptions', {'Authorization': 'Bearer secret-token', 'Content-Type': ct_nofile}, body_nofile, 400),
                ):
                    c = http.client.HTTPConnection(*server.server_address)
                    c.request('POST', path, req_body, hdrs)
                    r = c.getresponse(); r.read(); c.close()
                    self.assertEqual(r.status, expected)
                store.close()
            finally:
                server.shutdown(); server.server_close(); thread.join()


if __name__ == '__main__': unittest.main()
