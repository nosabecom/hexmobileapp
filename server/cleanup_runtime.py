"""Bundled local GGUF cleanup runtime managed directly by hex_server.py (no Ollama required).

Runs a private, loopback-only llama-server worker alongside transcribe.cpp using the
best available GPU backend (CUDA on NVIDIA when available, otherwise Vulkan/CPU),
keeping both Cohere Transcribe and our fine-tuned Qwen cleanup model warm in VRAM
inside one unified server lifecycle.
"""
from __future__ import annotations

import atexit
import hashlib
import http.client
import json
import logging
import os
from pathlib import Path
import shutil
import socket
import subprocess
import threading
import time
import urllib.error
import urllib.request

BUNDLED_CATALOG = [
    dict(
        id='hex-cleanup-qwen',
        name='Hex Cleanup Qwen 3 1.7B (Bundled)',
        size='1.1 GB',
        bytes=1107409312,
        detail='Recommended · 94.7% accuracy · ~90 ms on RTX 4060 · no Ollama needed · fits with Cohere 2.0',
        rel_path='qwen3-1.7b-v2/Qwen3-1.7B.Q4_K_M.gguf',
        sha256='607b59e89b02e379b007c98bc7d264bcad52ba508ede3130d23689b7045f2b0d',
        hf_repo='Nosabecom/hex-cleanup-v2-gguf',
        hf_path='qwen3-1.7b-v2/Qwen3-1.7B.Q4_K_M.gguf',
        qwen3_no_think=True,
    ),
    dict(
        id='hex-cleanup-gemma4',
        name='Hex Cleanup Gemma 4 E2B (Bundled)',
        size='3.2 GB',
        bytes=3426663840,
        detail='Strongest long-form · 96% accuracy · no Ollama needed · best with Parakeet or Cohere Nano',
        rel_path='gemma4-e2b-v2/gemma-4-E2B-it.Q4_K_M.gguf',
        sha256='891390b72d9816d210a41e3d1db1ce993a2b4122d1f47fbb4961bf6d903854bd',
        hf_repo='Nosabecom/hex-cleanup-v2-gguf',
        hf_path='gemma4-e2b-v2/gemma-4-E2B-it.Q4_K_M.gguf',
        qwen3_no_think=False,
    ),
    dict(
        id='hex-cleanup-gemma3',
        name='Hex Cleanup Gemma 3 1B (Bundled)',
        size='1.0 GB',
        bytes=1069306304,
        detail='Ultra-light Q8_0 · no Ollama needed · minimal VRAM',
        rel_path='gemma3-1b/gemma-3-1b-it.Q8_0.gguf',
        sha256='e1966cb6782ddfe3e5b3c5e0ea201686743bcab1829afd21f3174599ef923210',
        hf_repo='Nosabecom/hex-cleanup-v2-gguf',
        hf_path='gemma3-1b/gemma-3-1b-it.Q8_0.gguf',
        qwen3_no_think=False,
    ),
]


def _pick_free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(('127.0.0.1', 0))
        return int(s.getsockname()[1])


def find_llama_server_binary(server_root: Path | None = None) -> Path | None:
    """Locate a local llama-server executable (env override -> server/native -> PATH)."""
    env_bin = os.environ.get('HEX_LLAMA_SERVER', '').strip()
    if env_bin:
        p = Path(env_bin)
        if p.is_file():
            return p
    exe = 'llama-server.exe' if os.name == 'nt' else 'llama-server'
    root = Path(server_root) if server_root is not None else Path(__file__).resolve().parent
    candidates = [
        root / 'native' / 'llama-server' / exe,
        root / 'native' / exe,
    ]
    for c in candidates:
        if c.is_file():
            return c
    found = shutil.which(exe) or shutil.which('llama-server')
    return Path(found) if found else None


class BundledCleanupRuntime:
    """Owns one private local llama-server worker for fine-tuned Hex cleanup GGUFs."""

    IDLE_WAKE_SECONDS = 15.0
    _SHADER_WARMUP_PROMPT = (
        'uh so basically I was thinking we should probably go ahead and check the server logs '
        'tomorrow morning because like yesterday when I tried to run the build it kept taking '
        'forever and um I am not totally sure whether it was the network connection or the '
        'graphics driver or something else on the laptop so yeah let us check that first'
    )

    def __init__(self, models_dir: Path | str | None = None, backend: str = 'auto', server_root: Path | None = None):
        self.server_root = (Path(server_root) if server_root is not None else Path(__file__).resolve().parent).resolve()
        self.models_dir = (Path(models_dir) if models_dir is not None else (self.server_root / 'models')).resolve()
        self.cleanup_dir = self.models_dir / 'cleanup'
        self.backend = backend
        self._lock = threading.RLock()
        self._proc: subprocess.Popen | None = None
        self._port: int | None = None
        self._loaded_id: str | None = None
        self._conn: http.client.HTTPConnection | None = None
        self._last_use: float = 0.0
        self._shader_warmed: bool = False
        self._warm_lock = threading.Lock()
        self._warming: bool = False
        self._gpu_device_checked: bool = False
        self._gpu_device: str | None = None
        self._download_lock = threading.Lock()
        self._download_progress: dict[str, str | None] = {}
        atexit.register(self.close)

    def definition(self, model_id: str) -> dict:
        key = (model_id or '').strip().lower().split(':', 1)[0]
        for entry in BUNDLED_CATALOG:
            if entry['id'] == key:
                return entry
        raise ValueError(f'Unknown bundled cleanup model: {model_id}')

    def model_path(self, entry: dict) -> Path:
        return self.cleanup_dir / entry['rel_path']

    def is_installed(self, model_id: str) -> bool:
        try:
            entry = self.definition(model_id)
        except ValueError:
            return False
        path = self.model_path(entry)
        return path.is_file() and path.stat().st_size == entry['bytes']

    def binary(self) -> Path | None:
        return find_llama_server_binary(self.server_root)

    def is_ready_to_run(self, model_id: str) -> bool:
        return self.binary() is not None and self.is_installed(model_id)

    def catalog(self, active_model: str = '', active_provider: str = '') -> list[dict]:
        has_bin = self.binary() is not None
        active_key = (active_model or '').strip().lower().split(':', 1)[0]
        with self._download_lock:
            progress = dict(self._download_progress)
        items = []
        for entry in BUNDLED_CATALOG:
            installed = self.is_installed(entry['id'])
            detail = entry['detail']
            if not has_bin:
                detail = 'Run scripts/setup-unified-server to install bundled GPU engine · ' + detail
            items.append({
                'id': entry['id'],
                'name': entry['name'],
                'size': entry['size'],
                'detail': detail,
                'installed': installed and has_bin,
                'gguf_present': installed,
                'engine_present': has_bin,
                'provider': 'bundled',
                'active': active_provider == 'bundled' and active_key == entry['id'],
                'download': progress.get(entry['id']),
            })
        return items

    def download_model(self, model_id: str) -> None:
        """Download a pinned bundled cleanup GGUF in the background with SHA-256 verification."""
        entry = self.definition(model_id)
        if self.is_installed(model_id):
            return
        with self._download_lock:
            cur = self._download_progress.get(entry['id'])
            if cur and cur.startswith('Downloading'):
                return
            self._download_progress[entry['id']] = 'Downloading…'

        def _run():
            path = self.model_path(entry)
            path.parent.mkdir(parents=True, exist_ok=True)
            partial = path.with_suffix('.gguf.part')
            try:
                url = f"https://huggingface.co/{entry['hf_repo']}/resolve/main/{entry['hf_path']}"
                headers = {}
                hf_tok = os.environ.get('HF_TOKEN', '').strip()
                if not hf_tok:
                    tok_file = Path.home() / '.cache' / 'huggingface' / 'token'
                    if tok_file.is_file():
                        hf_tok = tok_file.read_text(encoding='utf-8').strip()
                if hf_tok:
                    headers['Authorization'] = f'Bearer {hf_tok}'
                req = urllib.request.Request(url, headers=headers)
                digest = hashlib.sha256()
                count = 0
                with urllib.request.urlopen(req, timeout=60) as resp, partial.open('wb') as out:
                    while chunk := resp.read(1024 * 1024):
                        count += len(chunk)
                        if count > entry['bytes']:
                            raise ValueError('Downloaded cleanup model exceeds expected size')
                        out.write(chunk)
                        digest.update(chunk)
                        pct = min(100, int(count * 100 // entry['bytes']))
                        with self._download_lock:
                            self._download_progress[entry['id']] = f'Downloading {pct}%'
                if count != entry['bytes'] or digest.hexdigest() != entry['sha256']:
                    raise ValueError('Bundled cleanup model SHA-256 checksum mismatch')
                partial.replace(path)
                with self._download_lock:
                    self._download_progress[entry['id']] = None
            except Exception as err:
                partial.unlink(missing_ok=True)
                logging.warning('Bundled cleanup download failed for %s: %s', entry['id'], err)
                with self._download_lock:
                    self._download_progress[entry['id']] = 'Download failed; check HF_TOKEN or network'

        threading.Thread(target=_run, daemon=True).start()

    def _is_alive(self) -> bool:
        return self._proc is not None and self._proc.poll() is None and self._port is not None

    def _wait_healthy(self, port: int, timeout_s: float = 35.0) -> None:
        deadline = time.monotonic() + timeout_s
        while time.monotonic() < deadline:
            if self._proc is not None and self._proc.poll() is not None:
                stderr_tail = ''
                if self._proc.stderr is not None:
                    try:
                        stderr_tail = self._proc.stderr.read(2048).decode('utf-8', errors='replace').strip()
                    except Exception:
                        pass
                raise RuntimeError(f'Bundled llama-server exited early ({self._proc.returncode}): {stderr_tail[:240]}')
            try:
                conn = http.client.HTTPConnection('127.0.0.1', port, timeout=1.5)
                try:
                    conn.request('GET', '/health')
                    resp = conn.getresponse()
                    resp.read(4096)
                    if resp.status == 200:
                        return
                finally:
                    conn.close()
            except OSError:
                pass
            time.sleep(0.25)
        raise TimeoutError('Bundled llama-server did not become healthy in time')

    def _preferred_gpu_device(self, binary: Path) -> str | None:
        if self.backend == 'cpu':
            return None
        if self._gpu_device_checked:
            return self._gpu_device
        self._gpu_device_checked = True
        try:
            run_kwargs: dict = {
                'stdin': subprocess.DEVNULL,
                'stdout': subprocess.PIPE,
                'stderr': subprocess.STDOUT,
                'cwd': str(binary.parent),
                'timeout': 5.0,
                'text': True,
                'encoding': 'utf-8',
                'errors': 'replace',
            }
            if os.name == 'nt':
                run_kwargs['creationflags'] = getattr(subprocess, 'CREATE_NO_WINDOW', 0x08000000)
            res = subprocess.run([str(binary), '--list-devices'], **run_kwargs)
            cuda_devices: list[tuple[str, str]] = []
            vulkan_devices: list[tuple[str, str]] = []
            for line in (res.stdout or '').splitlines():
                stripped = line.strip()
                if ':' not in stripped:
                    continue
                dev_id, desc = stripped.split(':', 1)
                dev_id = dev_id.strip()
                desc = desc.strip()
                if dev_id.startswith('CUDA'):
                    cuda_devices.append((dev_id, desc))
                elif dev_id.startswith('Vulkan'):
                    vulkan_devices.append((dev_id, desc))

            if cuda_devices:
                for dev_id, desc in cuda_devices:
                    low = desc.lower()
                    if any(k in low for k in ('nvidia', 'geforce', 'rtx', 'gtx', 'quadro', 'tesla', 'titan')):
                        self._gpu_device = dev_id
                        return dev_id
                self._gpu_device = cuda_devices[0][0]
                return self._gpu_device

            if vulkan_devices:
                for dev_id, desc in vulkan_devices:
                    low = desc.lower()
                    if any(k in low for k in ('nvidia', 'geforce', 'rtx', 'gtx', 'radeon', 'amd')):
                        self._gpu_device = dev_id
                        return dev_id
                self._gpu_device = next(
                    (dev_id for dev_id, _ in vulkan_devices if dev_id == 'Vulkan0'),
                    vulkan_devices[0][0],
                )
                return self._gpu_device
        except Exception as err:
            logging.debug('Could not enumerate llama-server GPU devices: %s', err)
        return None

    def _preferred_vulkan_device(self, binary: Path) -> str | None:
        return self._preferred_gpu_device(binary)

    def ensure_started(self, model_id: str, timeout_s: float = 35.0) -> int:
        with self._lock:
            entry = self.definition(model_id)
            if self._is_alive() and self._loaded_id == entry['id']:
                return self._port
            binary = self.binary()
            if binary is None:
                raise RuntimeError(
                    'Bundled llama-server binary not found. Run scripts/setup-unified-server to install it.'
                )
            gguf = self.model_path(entry).resolve()
            if not self.is_installed(entry['id']):
                raise RuntimeError(f'Bundled cleanup model not installed: {gguf}')
            self.close()
            port = _pick_free_port()
            ngl = '0' if self.backend == 'cpu' else '99'
            cmd = [
                str(binary),
                '--model', str(gguf),
                '--host', '127.0.0.1',
                '--port', str(port),
                '--ctx-size', '2048',
                '--n-gpu-layers', ngl,
                '--flash-attn', 'on',
                '--no-webui',
                '--log-disable',
            ]
            gpu_dev = self._preferred_gpu_device(binary)
            if gpu_dev:
                logging.info('Bundled llama-server selected GPU device: %s', gpu_dev)
                cmd.extend(['--device', gpu_dev, '--split-mode', 'none'])
            if entry.get('qwen3_no_think'):
                cmd.extend(['--reasoning-budget', '0'])
            popen_kwargs: dict = {
                'stdin': subprocess.DEVNULL,
                'stdout': subprocess.DEVNULL,
                'stderr': subprocess.PIPE,
                'cwd': str(binary.parent),
            }
            if os.name == 'nt':
                popen_kwargs['creationflags'] = getattr(subprocess, 'CREATE_NO_WINDOW', 0x08000000)
            self._proc = subprocess.Popen(cmd, **popen_kwargs)
            self._port = port
            self._loaded_id = entry['id']
            self._shader_warmed = False
            try:
                self._wait_healthy(port, timeout_s=timeout_s)
            except Exception:
                self.close()
                raise
            return port

    def warm_in_background(self, model_id: str) -> None:
        if not self.is_ready_to_run(model_id):
            return
        with self._warm_lock:
            if self._warming:
                return
            self._warming = True

        def _warm():
            try:
                entry = self.definition(model_id)
                if not self._lock.acquire(blocking=False):
                    return
                try:
                    self.ensure_started(entry['id'], timeout_s=45.0)
                    now = time.monotonic()
                    if not self._shader_warmed:
                        # Warm GPU kernels / flash-attn pipelines with a realistic prompt size once per worker.
                        self.chat(
                            entry['id'],
                            'Clean up this spoken transcript into natural written text.',
                            self._SHADER_WARMUP_PROMPT,
                            max_tokens=16,
                            timeout_s=25.0,
                        )
                        self._shader_warmed = True
                    elif now - self._last_use > self.IDLE_WAKE_SECONDS:
                        # Page weights back into VRAM and ramp dGPU out of P8 while the user speaks.
                        self.chat(
                            entry['id'],
                            'Return ok.',
                            'ok',
                            max_tokens=1,
                            timeout_s=10.0,
                        )
                finally:
                    self._lock.release()
            except Exception as err:
                logging.warning('Bundled cleanup warm failed: %s', err)
            finally:
                with self._warm_lock:
                    self._warming = False

        threading.Thread(target=_warm, daemon=True).start()

    def chat(self, model_id: str, system_prompt: str, user_prompt: str, max_tokens: int, timeout_s: float = 12.0) -> str:
        with self._lock:
            entry = self.definition(model_id)
            port = self.ensure_started(entry['id'], timeout_s=max(timeout_s, 35.0))
            payload: dict = {
                'model': entry['id'],
                'messages': [
                    {'role': 'system', 'content': system_prompt},
                    {'role': 'user', 'content': user_prompt},
                ],
                'temperature': 0.0,
                'top_p': 1.0,
                'repeat_penalty': 1.05,
                'max_tokens': max_tokens,
                'stream': False,
            }
            if entry.get('qwen3_no_think'):
                payload['chat_template_kwargs'] = {'enable_thinking': False}
            body = json.dumps(payload).encode('utf-8')
            # llama-server (cpp-httplib) closes idle keep-alive sockets after 5s, causing
            # WinError 10053 aborts on normal dictation gaps. Loopback connect is <0.3 ms.
            headers = {
                'Content-Type': 'application/json',
                'Accept': 'application/json',
                'Connection': 'close',
                'Content-Length': str(len(body)),
            }

            for attempt in range(2):
                conn = http.client.HTTPConnection('127.0.0.1', port, timeout=timeout_s)
                try:
                    conn.request('POST', '/v1/chat/completions', body=body, headers=headers)
                    resp = conn.getresponse()
                    raw = resp.read(512 * 1024)
                    if resp.status >= 500:
                        if attempt == 0:
                            logging.warning('Bundled cleanup returned HTTP %s; respawning worker', resp.status)
                            self.close()
                            port = self.ensure_started(entry['id'], timeout_s=max(timeout_s, 35.0))
                            continue
                        self.close()
                        raise RuntimeError(f'Bundled cleanup returned HTTP {resp.status}')
                    if resp.status >= 400:
                        raise RuntimeError(f'Bundled cleanup returned HTTP {resp.status}')
                    data = json.loads(raw.decode('utf-8'))
                    choices = data.get('choices') or []
                    if not choices or not isinstance(choices[0], dict):
                        raise ValueError('Bundled cleanup returned no choices')
                    content = (choices[0].get('message') or {}).get('content')
                    if not isinstance(content, str):
                        raise ValueError('Bundled cleanup returned no message content')
                    self._last_use = time.monotonic()
                    return content
                except (http.client.HTTPException, ConnectionError, TimeoutError, OSError) as err:
                    needs_restart = isinstance(err, TimeoutError) or not self._is_alive()
                    if needs_restart:
                        self.close()
                    if attempt == 1:
                        raise
                    logging.warning('Bundled cleanup request failed (%s); retrying on worker', err)
                    port = self.ensure_started(entry['id'], timeout_s=max(timeout_s, 35.0))
                finally:
                    try:
                        conn.close()
                    except Exception:
                        pass

    def close(self) -> None:
        with self._lock:
            if self._conn is not None:
                try:
                    self._conn.close()
                except Exception:
                    pass
                self._conn = None
            proc = self._proc
            self._proc = None
            self._port = None
            self._loaded_id = None
            self._shader_warmed = False
            self._last_use = 0.0
            if proc is not None and proc.poll() is None:
                try:
                    proc.terminate()
                    proc.wait(timeout=4.0)
                except Exception:
                    try:
                        proc.kill()
                    except Exception:
                        pass
