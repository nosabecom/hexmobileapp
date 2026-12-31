# Hex Mobile

An independent Android companion inspired by [Hex](https://anoma.ly/hex).
Keep your keyboard, tap a text field, and use the movable Hex bubble to dictate.

## What works in this first build

- Native Android accessibility overlay. Starts on the right, drags anywhere,
  remembers its position, and hides outside editable fields and in passwords.
- Semi-transparent by default. **Bubble appearance** adjusts size (75–150%) and
  transparency (0–70%) with a live preview; both apply to the recording bar too.
  Even the smallest setting keeps a 48 dp touch target.
- Hex-inspired dot-scope recording bar: voice-reactive paired dot waves, pearl
  while recording, blue while processing, and a compact hairline hexagon at rest.
- Tap to start/stop. Hold while recording/processing to cancel; hold the idle bubble
  for 0.6 seconds to paste the last transcript into the currently focused field.
  Recording notification includes Cancel.
  Maximum recording: two minutes. Locking the screen cancels recording.
- **Keep screen on while using Hex** is enabled by default. Hex screens and active
  bubble recording/transcription stay awake, including retries. When dictation
  finishes, fails, or is cancelled, other apps return to the normal screen timeout.
  The idle bubble does not keep the phone awake. Turn this off on Hex's main screen
  to use the normal timeout everywhere. The power button still locks the phone.
- After a server dictation fails, a small circular retry arrow appears
  to the left of the bubble. Tap it to transcribe the same audio again without
  recording. Once transcription succeeds, the retry arrow hides automatically.
  The most recent recording stays only in memory until transcription succeeds, the next recording,
  cancellation, screen lock, or service exit. On-device recognition does not expose
  replayable audio, so the retry arrow is available in server mode only.
- Replaces the current selection without dropping surrounding text. If focus,
  text or selection changes, retains the transcript in memory for explicit recovery.
  On Android 13 and newer, fields that hide their accessibility cursor can use
  Android's text-input connection instead, without changing your keyboard or clipboard.
  If neither interface provides a safe insertion point, recording still works and
  the transcript remains available for recovery.
  A small gold dot marks an unconfirmed insertion. If a field rejects recovery, Hex
  copies the transcript and tries the editor’s Paste action. The last transcript is
  kept only in memory until replaced, discarded/copied in Hex, or the process exits.
- Optional Android **on-device** recognizer; no silent cloud fallback.
- Private server mode over **Tailscale HTTPS**, with an additional bearer token.
- **Transcript history** saves completed dictations on the phone, including words
  that could not be inserted. Search, read the full text, copy, share, inspect the
  original before customizations, and delete individual entries or clear history.
- **Transcript cleanup (post-processing)** turns raw speech transcripts into what you
  actually meant to say — fixing misheard words (using your synced NewEra vocabulary),
  verbal fillers, stutters, false starts, self-corrections, punctuation, and formatting.
  Runs on Godseye with a local LLM (Ollama, `llama-server`, or LM Studio) or any
  OpenAI-compatible / Anthropic HTTPS API, with automatic offline rule-based cleanup as
  a fast fallback so words are never lost. Configure style, provider, and preview live
  samples in **Transcript cleanup**. See [post-processing](docs/post-processing.md).
- **NewEra customizations** syncs desktop modes, corrections, ordered built-in
  transformations, and the actual custom TypeScript/JavaScript transformations.
  Shared vocabulary pronunciation aliases also sync as phrase corrections.
  Cached rules and scripts run on the phone in both recognition modes, including
  offline. NewEra remains the source of truth.
- Eight checksum-verified server model downloads, including **Parakeet Unified
  English**, **Cohere Transcribe 2.0** (2B, Apache 2.0), **Cohere Transcribe 2.0
  Nano** (450M, Apache 2.0), and **Cohere Transcribe (03-2026)**, using the same
  transcribe.cpp model family and GGUF weights as desktop Hex. Cohere Transcribe
  2.0 and Nano support clean vs. verbatim transcripts, optional 14-language
  auto-detection, and native energy-split long-form audio. One model and its
  inference session stay resident at a time. The server preloads the last
  prepared model at startup.
- Focus-triggered preflight opens the server connection and warms the selected model
  before audio arrives. After idle, a synthetic silent warmup wakes the GPU.
- Recording starts directly from the accessibility bubble. No temporary activity
  opens, so the editor stays resumed and the keyboard keeps its focus. Cancelled
  startup requests cannot start a later microphone session.

This is a first functional port of the interaction and visual language, not the
full desktop application. The server transcribes after recording stops. Live
streaming, recognition hints, and phone-local GGUF inference are not
implemented. English is selected by default for server inference, with optional
14-language auto-detection and clean/verbatim transcript style on Cohere
Transcribe 2.0 and 2.0 Nano. Model weights remain on the chosen server, not the
phone (including Cohere Transcribe 2.0 Nano, since transcribe.cpp and
sherpa-onnx do not yet ship an Android runtime for the cohere_v2 architecture).

![Bubble appearance settings](docs/appearance.png)

## Build

JDK 17 or newer, Android SDK 36, and an Android SDK path via `ANDROID_HOME` or
`local.properties`. The Gradle wrapper pins Gradle 9.1.0; AGP is 9.0.1.

```sh
./gradlew :app:assembleDebug :app:lintDebug
```

APK: `app/build/outputs/apk/debug/app-debug.apk`.
Minimum Android version: 12 / API 31. No JavaScript build toolchain is needed.

## Server (Windows / Godseye)

From `server/`:

```powershell
uv sync --python 3.12 --frozen
.\.venv\Scripts\python.exe hex_server.py --backend vulkan
```

The installed transcribe.cpp native wheel includes Vulkan support. The server
creates `.server-token` on first launch. Keep that private. Enter its value in the
app's server token field. Audio stays in memory; by default transcripts are not
logged. Native engine diagnostics may report model names and buffer sizes.

### Optional fine-tuning corpus logging (off by default)

If you want to collect your own private dataset of transcriptions and
post-dictation corrections for fine-tuning `hex-cleanup-qwen`, corpus logging is
available as an explicit opt-in:

- **Server**: pass `--corpus-log` (or set `HEX_CORPUS_LOG=1`) to append private
  monthly JSONL logs under `server/logs/` (`0600` on POSIX, gitignored) and enable
  authenticated `POST /logs/events`, `GET /logs/stats`, and `GET /logs/export`.
- **Android**: enable **Log transcripts & edits for fine-tuning** in Hex Mobile
  (off by default) to log post-insertion edits, manual history corrections, and
  offline transcripts to your private server. Password fields are never logged.
- **NewEra desktop**: pass `-SyncHistory` to `scripts/sync-newera.ps1` /
  `scripts/install-newera-sync.ps1`, and optionally run
  `scripts/install-newera-corrections.ps1` for best-effort post-paste edit
  capture in non-password fields.
- **Export**: run `python3 training/import_logs.py` to correlate raw ASR,
  cleanups, guardrail rejections, and user edits into reviewable training pairs.

The server listens **only on loopback**. Inspect existing Serve routes before
choosing an unused HTTPS port:

```powershell
tailscale serve status
tailscale serve --bg --https=8444 http://127.0.0.1:8765
```

Configure the phone with `https://<host>.<tailnet>.ts.net:8444`, and leave Tailscale
connected on both devices. This is private Serve, not public Funnel. The configured
host for this workspace is documented in `docs/validation.md`.

Open **Transcription models** in the app to download and select a model. All files
are pinned to upstream revisions and checked against SHA-256 before use. Disk
usage is shown before download. Models are loaded on demand; the first transcription
can still take longer if a request arrives before preparation finishes, or if the
host is waking up. Parakeet and Cohere
were installed on Godseye during development. Other catalog entries require testing.

Run `scripts/install-server-task.ps1` from an elevated PowerShell to register
inference at startup (after a 30-second delay) and user logon. The task runs with
limited user privileges without a desktop sign-in or stored password.
To remove it: stop and unregister `Hex Mobile Inference` in Task Scheduler, then
run `tailscale serve --https=8444 off` to remove only this service's route.

## Android setup

1. Install the APK. Open Hex and grant microphone access.
2. Read the accessibility disclosure and enable Hex Mobile in Android settings.
   Sideloaded apps may require **App info → ⋮ → Allow restricted settings** first.
3. Choose offline phone recognition, or save the server URL and token and pick a model.
4. Open **Bubble appearance** to customize the blip and recording bar.
5. Open a normal text field in another app and tap the bubble. Tap again to finish.
6. Open **Transcript history** to find previous dictations after restarting Hex.
   New dictations are saved automatically; older in-memory-only dictations cannot
   be recovered retroactively. Uninstalling Hex or clearing app data removes history.
7. If the text did not arrive, focus the intended field and hold the idle bubble.
   If Hex says it copied the text, use that field’s normal **Paste** command.
   **Recover last transcript** in Hex also offers Copy and Discard.

See [NewEra customization sync](docs/newera-sync-and-history.md) for desktop setup,
offline behavior, history, and validation.

Accessibility sees the focused field and cursor so it can insert text. Field
contents are never sent to the server. Password fields are excluded. Some custom
editors and WebViews do not expose the needed accessibility actions. The current
`ACTION_SET_TEXT` replacement may not preserve rich-text formatting. There is no
claim of compatibility with every app.

## Tests

```sh
python3 -m unittest discover -s server/tests -v
```

`scripts/test-emulator.ps1` builds, installs, and runs the Android instrumentation
suite on an emulator only. Configure its server URL/token first. Tests use a separate
`Hex Test Fields` fixture app and the public JFK sample from whisper.cpp. Real-model
tests require Parakeet Unified English and Cohere installed on the server. Tests
exercise focus, selections, empty fields, password exclusion, cancellation,
microphone foreground-service startup, saved appearance controls and overlay
resizing, editor lifecycle continuity, hold-to-paste recovery, rejected/ignored edits,
  drag/cancel gestures, and real model transcription/insertion.

The S21 is configured with Hex accessibility and microphone access, Parakeet on
Godseye, and the private Tailscale endpoint. Wispr Flow is stopped. Both installed
models passed prerecorded-speech transcription over the phone’s HTTPS connection.

See [validation](docs/validation.md) for actual results and remaining device checks.
See [keep-screen-on validation](docs/keep-screen-on.md) for 0.2.2 and pending device checks.
See [third-party notices](THIRD_PARTY_NOTICES.md) for attribution and port differences.

See [reload and recovery validation](docs/reload-and-recovery.md) for 0.1.4, and
[latency and keyboard handoff validation](docs/latency-and-handoff.md) for the
previous 0.1.3 changes and measurements.
