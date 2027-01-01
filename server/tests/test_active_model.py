"""One active model shared by every device: nothing may cross-load a second one by accident."""
import http.client
import io
import json
from pathlib import Path
import struct
import sys
import tempfile
import threading
from types import SimpleNamespace
import unittest
from unittest.mock import MagicMock, patch
import wave
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from hex_server import make_server
from model_store import CATALOG, ModelStore

COHERE = 'cohere_transcribe_2'
PARAKEET = 'parakeet_unified_en'
WHISPER = 'whisper_turbo'
FILES = {m['file']: m['id'] for m in CATALOG}


def wav(level=1000, frames=1600):
    out = io.BytesIO()
    with wave.open(out, 'wb') as f:
        f.setnchannels(1); f.setsampwidth(2); f.setframerate(16000)
        f.writeframes(struct.pack('<h', level) * frames)
    return out.getvalue()


class ActiveModelTests(unittest.TestCase):
    """The server starts with a Parakeet fallback while Cohere 2.0 is the persisted choice."""

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.directory = Path(directory.name)
        self.loads = []  # Every model whose weights were opened, in order.
        self.fail_loading = set()
        self.on_load = lambda model_id: None
        self.missing = set()

        def make_model(path, **_):
            model_id = FILES[Path(path).name]
            self.loads.append(model_id)
            self.on_load(model_id)
            if model_id in self.fail_loading:
                raise RuntimeError('out of memory')
            engine = MagicMock()
            engine.session.return_value.run.return_value.text = 'words from ' + model_id
            return engine

        runtime = patch.dict(sys.modules, {'transcribe_cpp': SimpleNamespace(Model=make_model)})
        runtime.start(); self.addCleanup(runtime.stop)
        installed = patch.object(ModelStore, 'installed', lambda _, model: model['id'] not in self.missing)
        installed.start(); self.addCleanup(installed.stop)

        (self.directory / 'active-model.json').write_text(json.dumps({'model': COHERE}))
        self.store = ModelStore(self.directory)
        self.server = make_server('127.0.0.1', 0, 'test-only', None, PARAKEET, self.store)
        thread = threading.Thread(target=self.server.serve_forever, daemon=True); thread.start()

        def stop():
            self.server.shutdown(); self.server.server_close(); thread.join(); self.store.close()
        self.addCleanup(stop)

    def request(self, method, path, body=None, token='test-only', **headers):
        c = http.client.HTTPConnection(*self.server.server_address, timeout=10)
        c.request(method, path, body, {'Authorization': 'Bearer ' + token, **headers})
        r = c.getresponse(); status, data = r.status, json.loads(r.read()); c.close()
        return status, data

    def transcribe(self, model=None, audio=None):
        headers = {'Content-Type': 'audio/wav'}
        if model is not None:
            headers['X-Hex-Model'] = model
        return self.request('POST', '/transcribe', audio or wav(), **headers)

    def activate(self, model):
        return self.request('PUT', '/models/active', json.dumps({'model': model}),
                            **{'Content-Type': 'application/json'})

    def persisted(self):
        return json.loads((self.directory / 'active-model.json').read_text())['model']

    def test_active_model_helper_prefers_loaded_then_persisted_then_fallback(self):
        self.assertEqual(self.store.active_model(PARAKEET), COHERE)
        self.store.prepare(WHISPER)
        self.assertEqual(self.store.active_model(PARAKEET), WHISPER)
        with tempfile.TemporaryDirectory() as empty:
            self.assertEqual(ModelStore(empty).active_model(PARAKEET), PARAKEET)

    def test_prepare_without_a_chosen_model_follows_the_server(self):
        for headers in ({}, {'X-Hex-Model': ''}, {'X-Hex-Model': '  '},
                        {'X-Hex-Model': 'auto'}, {'X-Hex-Model': 'AUTO'}):
            with self.subTest(headers=headers):
                status, body = self.request('POST', '/prepare', **headers)
                self.assertEqual((status, body['model']), (200, COHERE))
        self.assertEqual(self.loads, [COHERE])

    def test_transcribe_without_a_chosen_model_follows_the_server(self):
        for model in (None, '', '  ', 'auto', 'Auto'):
            with self.subTest(model=model):
                status, body = self.transcribe(model)
                self.assertEqual(status, 200)
                self.assertEqual(body['model'], COHERE)
                self.assertEqual(body['text'], 'words from ' + COHERE)
        self.assertEqual(self.loads, [COHERE])

    def test_silence_reports_the_active_model_without_loading_anything(self):
        for model in (None, PARAKEET):
            status, body = self.transcribe(model, wav(0))
            self.assertEqual((status, body['text'], body['model']), (200, '', COHERE))
        self.assertEqual(self.loads, [])

    def test_explicit_model_header_still_works_for_older_clients(self):
        status, body = self.transcribe(WHISPER)
        self.assertEqual((status, body['model']), (200, WHISPER))
        self.assertEqual(self.transcribe()[1]['model'], WHISPER)

    def test_health_and_models_report_the_active_model(self):
        status, health = self.request('GET', '/health')
        self.assertEqual(status, 200)
        self.assertEqual((health['active_model'], health['model'], health['ready']), (COHERE, None, False))
        self.store.prepare(COHERE)
        health = self.request('GET', '/health')[1]
        self.assertEqual((health['active_model'], health['model'], health['ready']), (COHERE, COHERE, True))
        status, models = self.request('GET', '/models')
        self.assertEqual((status, models['active_model']), (200, COHERE))
        self.assertEqual([m['id'] for m in models['models'] if m['loaded']], [COHERE])

    def test_switching_persists_and_other_clients_follow(self):
        self.request('POST', '/prepare')
        status, body = self.activate(WHISPER)
        self.assertEqual((status, body), (200, {'active_model': WHISPER, 'ready': True, 'loaded': True}))
        self.assertEqual(self.persisted(), WHISPER)
        self.assertEqual(self.request('GET', '/health')[1]['active_model'], WHISPER)
        self.assertEqual(self.request('GET', '/models')[1]['active_model'], WHISPER)
        self.assertEqual(self.request('POST', '/prepare')[1]['model'], WHISPER)
        self.assertEqual(self.transcribe()[1]['model'], WHISPER)
        self.assertEqual(self.activate(WHISPER)[1]['loaded'], False)
        self.assertEqual(self.loads, [COHERE, WHISPER])
        # A restarted server picks the same model up again.
        self.assertEqual(ModelStore(self.directory).active_model(PARAKEET), WHISPER)

    def test_rejected_switches_leave_the_active_model_alone(self):
        self.request('POST', '/prepare')
        self.missing.add(PARAKEET)
        for model, message in (('nope', 'Unknown model'), ('../other', 'Unknown model'), ('', 'Unknown model'),
                               (PARAKEET, 'Download this model first')):
            with self.subTest(model=model):
                self.assertEqual(self.activate(model), (400, {'error': message}))
        json_type = {'Content-Type': 'application/json'}
        for body, headers, expected in (
            ('{}', json_type, 400), ('[]', json_type, 400), ('{"model": 3}', json_type, 400),
            ('{oops', json_type, 400), ('{"model": "x"}', {'Content-Type': 'text/plain'}, 415),
            ('{"model": "%s"}' % ('x' * 5000), json_type, 413),
        ):
            with self.subTest(body=body[:20]):
                self.assertEqual(self.request('PUT', '/models/active', body, **headers)[0], expected)
        self.assertEqual(self.request('PUT', '/models/active', '{}', token='wrong', **json_type)[0], 401)
        self.assertEqual((self.store.loaded, self.persisted(), self.loads), (COHERE, COHERE, [COHERE]))

    def test_failed_load_falls_back_to_the_previous_choice(self):
        self.request('POST', '/prepare')
        self.fail_loading.add(WHISPER)
        with self.assertLogs(level='ERROR'):
            self.assertEqual(self.activate(WHISPER)[0], 503)
        self.assertEqual(self.request('GET', '/health')[1]['active_model'], COHERE)
        self.assertEqual(self.transcribe()[1]['model'], COHERE)

    def test_requests_during_a_switch_do_not_undo_it(self):
        """The old model is unloaded and still persisted while the new one loads."""
        self.request('POST', '/prepare')
        loading, release = threading.Event(), threading.Event()
        self.addCleanup(release.set)

        def hold(model_id):
            if model_id == WHISPER:
                loading.set(); release.wait(10)
        self.on_load = hold
        results = {}

        def run(name, call):
            thread = threading.Thread(target=lambda: results.__setitem__(name, call()), daemon=True)
            thread.start()
            return thread
        threads = [run('switch', lambda: self.activate(WHISPER))]
        self.assertTrue(loading.wait(10))
        # Status stays readable mid-switch and already names the new model.
        self.assertEqual(self.request('GET', '/health')[1]['active_model'], WHISPER)
        threads.append(run('prepare', lambda: self.request('POST', '/prepare')))
        threads.append(run('transcribe', self.transcribe))
        for thread in threads[1:]:
            thread.join(0.2)
            self.assertTrue(thread.is_alive())
        release.set()
        for thread in threads:
            thread.join(10)
        self.assertEqual(results['switch'][0], 200)
        self.assertEqual(results['prepare'][1]['model'], WHISPER)
        self.assertEqual(results['transcribe'][1]['model'], WHISPER)
        self.assertEqual(self.loads, [COHERE, WHISPER])


if __name__ == '__main__': unittest.main()
