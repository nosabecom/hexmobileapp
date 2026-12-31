import http.client
import io
import json
from pathlib import Path
import struct
import sys
import tempfile
import threading
import unittest
from unittest.mock import patch
import wave

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from corpus_log import CorpusLogger
from hex_server import make_server
from postprocess import PostProcessor


def make_wav(level=1000, rate=16000, frames=3200):
    out = io.BytesIO()
    with wave.open(out, 'wb') as f:
        f.setnchannels(1)
        f.setsampwidth(2)
        f.setframerate(rate)
        f.writeframes(struct.pack('<h', level) * frames)
    return out.getvalue()


class CorpusLoggerUnitTests(unittest.TestCase):
    def test_ingest_dedupe_persists_across_reload(self):
        with tempfile.TemporaryDirectory() as tmp:
            logger = CorpusLogger(tmp)
            res1 = logger.ingest_client_events({
                'events': [
                    {
                        'event_type': 'client_correction',
                        'client_event_id': 'android:corr:1',
                        'machine': 'android',
                        'inserted_text': 'coin model',
                        'corrected_text': 'Qwen model',
                    },
                    {
                        'event_type': 'client_transcription',
                        'client_event_id': 'newera:history:42',
                        'machine': 'newera',
                        'raw_text': 'hello world',
                        'final_text': 'Hello world.',
                    },
                ]
            })
            self.assertEqual(res1['accepted'], 2)
            self.assertEqual(res1['duplicates'], 0)

            # Re-open logger on same dir and replay same IDs -> 0 accepted, 2 duplicates.
            logger2 = CorpusLogger(tmp)
            res2 = logger2.ingest_client_events({
                'events': [
                    {
                        'event_type': 'client_correction',
                        'client_event_id': 'android:corr:1',
                        'machine': 'android',
                        'inserted_text': 'coin model',
                        'corrected_text': 'Qwen model',
                    },
                    {
                        'event_type': 'client_transcription',
                        'client_event_id': 'newera:history:42',
                        'machine': 'newera',
                        'raw_text': 'hello world',
                        'final_text': 'Hello world.',
                    },
                ]
            })
            self.assertEqual(res2['accepted'], 0)
            self.assertEqual(res2['duplicates'], 2)
            stats = logger2.stats()
            self.assertEqual(stats['total_events'], 2)
            self.assertEqual(stats['by_type']['client_correction'], 1)
            self.assertEqual(stats['by_type']['client_transcription'], 1)

    def test_rejects_unknown_event_type(self):
        with tempfile.TemporaryDirectory() as tmp:
            logger = CorpusLogger(tmp)
            with self.assertRaises(ValueError):
                logger.ingest_client_events({'event_type': 'evil_type'})


class CorpusServerIntegrationTests(unittest.TestCase):
    def setUp(self):
        self.tmpdir = tempfile.TemporaryDirectory()
        self.logger = CorpusLogger(Path(self.tmpdir.name) / 'logs')
        self.pp = PostProcessor(
            Path(self.tmpdir.name) / '.postprocess.json',
            defaults={'provider': 'ollama', 'base_url': 'http://127.0.0.1:11434', 'model': 'hex-cleanup-qwen'},
        )
        self.raw_transcript = 'um so we should test the coin model today'
        self.server = make_server(
            '127.0.0.1',
            0,
            'secret-token',
            lambda data: self.raw_transcript,
            'cohere_transcribe_2',
            postprocessor=self.pp,
            corpus_logger=self.logger,
        )
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()
        self.tmpdir.cleanup()

    def req(self, method, path, body=None, headers=None):
        conn = http.client.HTTPConnection(*self.server.server_address)
        hdrs = {'Authorization': 'Bearer secret-token'}
        if headers:
            hdrs.update(headers)
        conn.request(method, path, body=body, headers=hdrs)
        resp = conn.getresponse()
        data = resp.read()
        resp_headers = dict(resp.getheaders())
        status = resp.status
        conn.close()
        return status, data, resp_headers

    def test_transcribe_logs_event_and_returns_id(self):
        with patch.object(self.pp, '_invoke_llm', return_value='So we should test the Qwen model today.'):
            status, body, hdrs = self.req(
                'POST',
                '/transcribe',
                body=make_wav(),
                headers={
                    'Content-Type': 'audio/wav',
                    'X-Hex-Postprocess': '1',
                    'X-Hex-Client': 'android-s21',
                },
            )
        self.assertEqual(status, 200)
        payload = json.loads(body)
        self.assertEqual(payload['text'], 'So we should test the Qwen model today.')
        self.assertTrue(payload['transcription_id'])
        self.assertEqual(hdrs.get('X-Hex-Transcription-Id'), payload['transcription_id'])

        exported = [json.loads(line) for line in self.logger.export_ndjson().splitlines()]
        self.assertEqual(len(exported), 1)
        rec = exported[0]
        self.assertEqual(rec['event_type'], 'transcription')
        self.assertEqual(rec['transcription_id'], payload['transcription_id'])
        self.assertEqual(rec['source'], 'android-s21')
        self.assertEqual(rec['raw_text'], self.raw_transcript)
        self.assertEqual(rec['cleaned_text'], 'So we should test the Qwen model today.')
        self.assertEqual(rec['cleanup_model'], 'hex-cleanup-qwen')
        self.assertEqual(rec['audio_ms'], 200)

    def test_guardrail_rejection_logs_raw_llm_output(self):
        self.raw_transcript = 'I will not die and I will not live today because of that thing'
        # Return something way too short to trigger the word-drop guardrail.
        with patch.object(self.pp, '_invoke_llm', return_value='Short.'):
            status, body, _ = self.req(
                'POST',
                '/transcribe',
                body=make_wav(),
                headers={'Content-Type': 'audio/wav', 'X-Hex-Postprocess': '1'},
            )
        self.assertEqual(status, 200)
        exported = [json.loads(line) for line in self.logger.export_ndjson().splitlines()]
        self.assertEqual(len(exported), 1)
        rec = exported[0]
        self.assertFalse(rec['postprocessed'])
        self.assertIn('dropped too many words', rec['error'])
        self.assertEqual(rec['llm_rejected_output'], 'Short.')

    def test_openai_endpoint_and_logs_api(self):
        boundary = 'hextestboundary'
        wav_bytes = make_wav()
        mp = (
            f'--{boundary}\r\n'
            f'Content-Disposition: form-data; name="model"\r\n\r\ndefault\r\n'
            f'--{boundary}\r\n'
            f'Content-Disposition: form-data; name="prompt"\r\n\r\nQwen, Godseye\r\n'
            f'--{boundary}\r\n'
            f'Content-Disposition: form-data; name="file"; filename="clip.wav"\r\n'
            f'Content-Type: audio/wav\r\n\r\n'
        ).encode('utf-8') + wav_bytes + f'\r\n--{boundary}--\r\n'.encode('utf-8')

        with patch.object(self.pp, '_invoke_llm', return_value='So we should test the Qwen model today.'):
            status, body, hdrs = self.req(
                'POST',
                '/v1/audio/transcriptions',
                body=mp,
                headers={'Content-Type': f'multipart/form-data; boundary={boundary}'},
            )
        self.assertEqual(status, 200)
        tid = hdrs.get('X-Hex-Transcription-Id')
        self.assertTrue(tid)

        # Ingest a linked correction via POST /logs/events
        corr = json.dumps({
            'events': [{
                'event_type': 'client_correction',
                'client_event_id': 'android:corr:test1',
                'machine': 'android',
                'client': 'hex-mobile',
                'transcription_id': tid,
                'app': 'com.whatsapp',
                'trigger': 'auto_edit',
                'inserted_text': 'So we should test the Qwen model today.',
                'corrected_text': 'So we should test the Qwen model tonight.',
            }]
        }).encode('utf-8')
        st, resp_body, _ = self.req('POST', '/logs/events', body=corr, headers={'Content-Type': 'application/json'})
        self.assertEqual(st, 200)
        self.assertEqual(json.loads(resp_body)['accepted'], 1)

        # Verify GET /logs/stats and GET /logs/export?type=client_correction
        st, stats_body, _ = self.req('GET', '/logs/stats')
        self.assertEqual(st, 200)
        stats = json.loads(stats_body)
        self.assertEqual(stats['total_events'], 2)
        self.assertEqual(stats['by_type']['transcription'], 1)
        self.assertEqual(stats['by_type']['client_correction'], 1)

        st, exp_body, _ = self.req('GET', '/logs/export?type=client_correction')
        self.assertEqual(st, 200)
        lines = [json.loads(x) for x in exp_body.decode('utf-8').splitlines() if x.strip()]
        self.assertEqual(len(lines), 1)
        self.assertEqual(lines[0]['transcription_id'], tid)
        self.assertEqual(lines[0]['corrected_text'], 'So we should test the Qwen model tonight.')

        # Health advertises corpus_logging
        st, health_body, _ = self.req('GET', '/health')
        self.assertEqual(st, 200)
        self.assertTrue(json.loads(health_body)['corpus_logging'])


if __name__ == '__main__':
    unittest.main()
