package dev.nosa.hex;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.media.*;
import android.os.*;
import android.speech.*;
import java.io.*;
import java.nio.*;
import java.util.*;

public class DictationService extends Service implements RecognitionListener {
  private static DictationService instance;
  private final Handler handler = new Handler(Looper.getMainLooper());
  private volatile boolean recording, cancelled;
  private SpeechRecognizer recognizer;
  private AudioRecord recorder;
  private boolean finishing;
  private long session;
  private BubbleService owner;
  private String engine;
  private String contextBefore = "";
  private String contextAfter = "";
  private final Runnable timeout = () -> stopRecording();

  static void stopCapture() {
    if (instance != null) instance.stopRecording();
  }

  static void cancelCapture() {
    if (instance != null) instance.cancel();
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int id) {
    if (intent != null && "cancel".equals(intent.getAction())) {
      if (BubbleService.instance != null) BubbleService.instance.cancel();
      else cancel();
      return START_NOT_STICKY;
    }
    long requested = intent == null ? -1 : intent.getLongExtra("session", -1);
    BubbleService requestedOwner = BubbleService.instance;
    if (requestedOwner == null || !requestedOwner.isStarting(requested)) {
      if (instance == null) stopSelf(id);
      return START_NOT_STICKY;
    }
    if (instance != null) {
      if (session != requested) requestedOwner.fail("Finishing the previous recording. Tap again.");
      return START_NOT_STICKY;
    }
    session = requested;
    owner = requestedOwner;
    engine = Prefs.local(this) ? "On-device" : Prefs.get(this).getString("model", "parakeet_unified_en");
    contextBefore = intent != null && intent.getStringExtra("contextBefore") != null
        ? intent.getStringExtra("contextBefore") : "";
    contextAfter = intent != null && intent.getStringExtra("contextAfter") != null
        ? intent.getStringExtra("contextAfter") : "";
    instance = this;
    try {
      NotificationManager nm = getSystemService(NotificationManager.class);
      nm.createNotificationChannel(
          new NotificationChannel(
              "dictation", "Dictation microphone", NotificationManager.IMPORTANCE_LOW));
      PendingIntent cancel =
          PendingIntent.getService(
              this,
              1,
              new Intent(this, DictationService.class).setAction("cancel"),
              PendingIntent.FLAG_IMMUTABLE);
      Notification n =
          new Notification.Builder(this, "dictation")
              .setSmallIcon(R.drawable.ic_hex)
              .setContentTitle("Hex is listening")
              .setContentText("Tap the bubble to finish, or cancel here.")
              .setOngoing(true)
              .addAction(new Notification.Action.Builder(null, "Cancel", cancel).build())
              .build();
      startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
      if (Prefs.local(this)) startLocal();
      else startRemote();
    } catch (Exception e) {
      fail("Could not start recording. Check microphone access and the selected recognition mode.");
    }
    return START_NOT_STICKY;
  }

  private void startLocal() {
    if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
      fail("No on-device recognizer. Select Godseye in Hex settings.");
      return;
    }
    recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(this);
    recognizer.setRecognitionListener(this);
    Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
    i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
    i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag());
    i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false);
    recording = true;
    recognizer.startListening(i);
    state("■");
    handler.postDelayed(timeout, 120000);
  }

  private void startRemote() throws IOException {
    if (Prefs.endpoint(this).isBlank()) {
      fail("Configure your Godseye server in Hex first.");
      return;
    }
    if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
        != android.content.pm.PackageManager.PERMISSION_GRANTED)
      throw new SecurityException("Microphone access revoked");
    int buffer =
        Math.max(
            6400,
            AudioRecord.getMinBufferSize(
                16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT));
    recorder =
        new AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            16000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            buffer);
    if (recorder.getState() != AudioRecord.STATE_INITIALIZED)
      throw new IOException("Microphone unavailable");
    recorder.startRecording();
    recording = true;
    state("■");
    handler.postDelayed(timeout, 120000);
    new Thread(
            () -> {
              boolean audioReady = false;
              try {
                ByteArrayOutputStream pcm = new ByteArrayOutputStream();
                byte[] buf = new byte[640];
                int meterTick = 0;
                while (recording && pcm.size() < 16000 * 2 * 120) {
                  int count = recorder.read(buf, 0, buf.length);
                  if (count < 0) {
                    if (!recording) break;
                    throw new IOException("Microphone stopped unexpectedly");
                  }
                  if (count > 0) {
                    pcm.write(buf, 0, count);
                    if (++meterTick % 3 == 0) {
                      double energy = 0;
                      for (int j = 0; j + 1 < count; j += 2) {
                        short sample = (short) ((buf[j] & 255) | (buf[j + 1] << 8));
                        energy += (double) sample * sample;
                      }
                      float db =
                          (float)
                              (20
                                  * Math.log10(
                                      Math.max(1e-6, Math.sqrt(energy / (count / 2)) / 32768)));
                      float level = Math.max(0, Math.min(1, (db + 40) / 30));
                      handler.post(
                          () -> {
                            if (!cancelled && current()) owner.level(level);
                          });
                    }
                  }
                }
                recording = false;
                synchronized (this) {
                  if (recorder != null) {
                    try {
                      recorder.stop();
                    } catch (IllegalStateException ignored) {
                    }
                    recorder.release();
                    recorder = null;
                  }
                }
                if (cancelled) return;
                handler.post(
                    () -> {
                      state("…");
                      stopForeground(STOP_FOREGROUND_REMOVE);
                    });
                byte[] data = pcm.toByteArray();
                if (data.length < 3200) {
                  handler.post(() -> fail("Recording too short. Please try again."));
                  return;
                }
                byte[] audio = wav(data);
                audioReady = true;
                handler.post(() -> {
                  if (!cancelled && current()) owner.retainRecording(audio, engine);
                });
                RemoteTranscriber.TranscriptResult result =
                    RemoteTranscriber.transcribeDetailed(
                        this, audio, engine, contextBefore, contextAfter);
                handler.post(() -> complete(result));
              } catch (Exception e) {
                String message = audioReady
                    ? "Transcription failed. Check your server connection, then tap the retry arrow."
                    : "Recording failed. Tap Hex to record again.";
                handler.post(
                    () -> fail(message));
              }
            },
            "hex-audio")
        .start();
  }

  static byte[] wav(byte[] pcm) {
    ByteBuffer b = ByteBuffer.allocate(44 + pcm.length).order(ByteOrder.LITTLE_ENDIAN);
    b.put("RIFF".getBytes())
        .putInt(36 + pcm.length)
        .put("WAVEfmt ".getBytes())
        .putInt(16)
        .putShort((short) 1)
        .putShort((short) 1)
        .putInt(16000)
        .putInt(32000)
        .putShort((short) 2)
        .putShort((short) 16)
        .put("data".getBytes())
        .putInt(pcm.length)
        .put(pcm);
    return b.array();
  }

  private void stopRecording() {
    if (!recording) return;
    recording = false;
    handler.removeCallbacks(timeout);
    state("…");
    if (recognizer != null) {
      recognizer.stopListening();
      handler.postDelayed(() -> fail("Recognition timed out. Try again."), 15000);
    }
  }

  record AiRetryOutcome(
      boolean success, String text, String mode, String error, String message) {}

  private record PipelineOutput(
      String rawOriginal,
      String finalText,
      Customizations.Result processed,
      String historyMode,
      String fallbackNote,
      String cleanupError,
      String transcriptionId) {}

  private static PipelineOutput runPipeline(
      Context context,
      RemoteTranscriber.TranscriptResult result,
      String before,
      String after) {
    String raw = result.rawText();
    String candidate = result.text();
    boolean usedAi =
        result.postprocessed()
            && !result.backend().isEmpty()
            && !"rules".equals(result.backend())
            && !"none".equals(result.backend());
    boolean usedBasic = false;
    if (Prefs.postprocessEnabled(context) && !result.postprocessed()) {
      String cleaned = TranscriptCleaner.clean(candidate);
      if (Prefs.contextAware(context) && (!before.isEmpty() || !after.isEmpty())) {
        cleaned = TranscriptCleaner.fitToContext(cleaned, before, after);
      }
      usedBasic = !cleaned.equals(raw);
      candidate = cleaned;
    } else if (result.postprocessed() && "rules".equals(result.backend())) {
      usedBasic = !candidate.equals(raw);
    }
    Customizations.Result processed = Customizations.process(context, candidate);
    String finalText = processed.text();
    if (!finalText.isBlank()
        && Prefs.contextAware(context)
        && (!before.isEmpty() || !after.isEmpty())) {
      finalText = TranscriptCleaner.applyBoundarySpacing(finalText, before, after);
    }
    String cleanupError = result.error() == null ? "" : result.error().trim();
    String mode = processed.mode();
    if (usedAi) mode += cleanupError.isEmpty() ? " · AI" : " · AI (partial)";
    else if (usedBasic) mode += " · Cleaned";
    String note = TranscriptCleaner.formatFallbackNote(cleanupError, usedAi);
    return new PipelineOutput(
        raw,
        finalText,
        processed,
        mode,
        note,
        cleanupError,
        result.transcriptionId() == null ? "" : result.transcriptionId());
  }

  /** Re-run AI cleanup on a saved raw transcript via Godseye's /postprocess endpoint. */
  static AiRetryOutcome retryAiCleanup(
      Context context,
      long historyId,
      String rawText,
      String previousText,
      String previousMode) {
    Context app = context.getApplicationContext();
    String safePrevMode = previousMode == null ? "" : previousMode;
    if (rawText == null || rawText.isBlank()) {
      return new AiRetryOutcome(false, previousText, safePrevMode, "No raw transcript available.", "No raw transcript available to clean.");
    }
    if (Prefs.endpoint(app).isBlank()) {
      return new AiRetryOutcome(false, previousText, safePrevMode, "No Godseye server configured.", "Configure your Godseye server in Hex first.");
    }
    try {
      RemoteTranscriber.TranscriptResult result =
          RemoteTranscriber.postprocessDetailed(app, rawText, Prefs.postprocessStyle(app));
      boolean usedAi =
          result.postprocessed()
              && !result.backend().isEmpty()
              && !"rules".equals(result.backend())
              && !"none".equals(result.backend());
      String error = result.error() == null ? "" : result.error().trim();
      if (!usedAi) {
        String reason =
            !error.isEmpty()
                ? error
                : "Server is set to rules-only cleanup. Pick an AI model in Transcript cleanup.";
        if (historyId >= 0) {
          try (TranscriptHistory history = new TranscriptHistory(app)) {
            history.update(historyId, previousText, safePrevMode, reason);
          } catch (android.database.SQLException ignored) {
          }
        }
        if (historyId >= 0 && historyId == MainActivity.lastHistoryId) {
          MainActivity.lastCleanupError = reason;
        }
        return new AiRetryOutcome(
            false, previousText, safePrevMode, reason, "AI cleanup failed: " + reason);
      }
      Customizations.Result processed = Customizations.process(app, result.text());
      String finalText = processed.text();
      String mode = processed.mode() + (error.isEmpty() ? " · AI" : " · AI (partial)");
      if (historyId >= 0) {
        try (TranscriptHistory history = new TranscriptHistory(app)) {
          history.update(historyId, finalText, mode, error);
        } catch (android.database.SQLException ignored) {
        }
      }
      MainActivity.updateAfterAiRetry(historyId, previousText, finalText, mode, error);
      String note =
          error.isEmpty()
              ? "AI cleanup updated."
              : TranscriptCleaner.formatFallbackNote(error, true);
      return new AiRetryOutcome(true, finalText, mode, error, note);
    } catch (Exception e) {
      String detail = e.getMessage();
      String reason =
          (detail != null && !detail.isBlank())
              ? detail.trim()
              : "Could not reach Godseye /postprocess.";
      return new AiRetryOutcome(
          false, previousText, safePrevMode, reason, "AI cleanup failed: " + reason);
    }
  }

  private void complete(String text) {
    String safe = text == null ? "" : text;
    complete(new RemoteTranscriber.TranscriptResult(safe, safe, false, "", null));
  }

  private void complete(RemoteTranscriber.TranscriptResult result) {
    if (cancelled || finishing || !current()) return;
    finishing = true;
    handler.removeCallbacksAndMessages(null);
    stopForeground(STOP_FOREGROUND_REMOVE);
    String raw = result.rawText();
    if ((raw == null || raw.isBlank()) && (result.text() == null || result.text().isBlank())) {
      owner.deliver(result.text());
      stopSelf();
      return;
    }
    state("…");
    String before = contextBefore;
    String after = contextAfter;
    new Thread(() -> {
      PipelineOutput output = runPipeline(this, result, before, after);
      handler.post(() -> finishTranscript(output));
    }, "hex-transform").start();
  }

  private void finishTranscript(PipelineOutput output) {
    if (cancelled || !current()) return;
    deliverProcessed(this, owner, output, engine);
    stopSelf();
  }

  // Reuse the recording without starting a microphone service or disturbing the editor.
  static void retryRecording(
      BubbleService owner,
      long session,
      byte[] audio,
      String engine,
      String before,
      String after) {
    Context app = owner.getApplicationContext();
    Handler main = new Handler(Looper.getMainLooper());
    String safeBefore = before == null ? "" : before;
    String safeAfter = after == null ? "" : after;
    new Thread(() -> {
      try {
        RemoteTranscriber.TranscriptResult result =
            RemoteTranscriber.transcribeDetailed(app, audio, engine, safeBefore, safeAfter);
        if (BubbleService.instance != owner || !owner.isCurrentSession(session)) return;
        boolean empty =
            (result.rawText() == null || result.rawText().isBlank())
                && (result.text() == null || result.text().isBlank());
        PipelineOutput output = empty ? null : runPipeline(app, result, safeBefore, safeAfter);
        main.post(() -> {
          if (BubbleService.instance != owner || !owner.isCurrentSession(session)) return;
          if (output == null) owner.deliver(result.text());
          else deliverProcessed(app, owner, output, engine);
        });
      } catch (Exception error) {
        main.post(() -> {
          if (BubbleService.instance == owner && owner.isCurrentSession(session))
            owner.fail("Transcription failed. Check your server connection, then tap the retry arrow.");
        });
      }
    }, "hex-retry").start();
  }

  private static void deliverProcessed(
      Context context, BubbleService owner, PipelineOutput output, String engine) {
    Customizations.Result processed = output.processed();
    long historyId = -1;
    try (TranscriptHistory history = new TranscriptHistory(context)) {
      historyId =
          history.add(
              processed.text(),
              output.rawOriginal(),
              output.historyMode(),
              engine,
              output.cleanupError());
    } catch (android.database.SQLException e) {
      android.widget.Toast.makeText(context, "Could not save history. Check available phone storage.", android.widget.Toast.LENGTH_LONG).show();
    }
    MainActivity.recordLastDictation(
        output.rawOriginal(), output.cleanupError(), output.historyMode(), historyId);
    if (output.fallbackNote() != null) {
      android.widget.Toast.makeText(context, output.fallbackNote(), android.widget.Toast.LENGTH_LONG).show();
    }
    if (processed.failed()) android.widget.Toast.makeText(context,
        "Custom transformations could not run. Kept your words; check NewEra sync and Android System WebView.",
        android.widget.Toast.LENGTH_LONG).show();
    if (output.finalText().isBlank()) owner.fail("Cleanup or customizations removed all text. Check the original in transcript history.", false);
    else owner.deliver(output.finalText(), output.rawOriginal(), output.transcriptionId(), historyId);
    if ("On-device".equals(engine)) {
      TrainingLogger.logOfflineTranscription(
          context,
          historyId,
          output.rawOriginal(),
          output.finalText(),
          output.historyMode(),
          engine,
          owner.currentForegroundPackage());
    } else {
      TrainingLogger.flushInBackground(context);
    }
  }

  private void fail(String message) {
    if (cancelled || finishing || !current()) return;
    finishing = true;
    owner.fail(message);
    stopSelf();
  }

  private void state(String s) {
    if (current() && !cancelled) owner.state(s);
  }

  private boolean current() {
    return owner != null && BubbleService.instance == owner && owner.isCurrentSession(session);
  }

  private void cancel() {
    cancelled = true;
    recording = false;
    if (recognizer != null) recognizer.cancel();
    stopSelf();
  }

  @Override
  public void onDestroy() {
    cancelled = true;
    recording = false;
    handler.removeCallbacksAndMessages(null);
    if (recognizer != null) {
      recognizer.destroy();
      recognizer = null;
    }
    synchronized (this) {
      if (recorder != null) {
        try {
          recorder.stop();
        } catch (IllegalStateException ignored) {
        }
      }
    }
    stopForeground(STOP_FOREGROUND_REMOVE);
    if (instance == this) instance = null;
    super.onDestroy();
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }

  @Override
  public void onReadyForSpeech(Bundle b) {}

  @Override
  public void onBeginningOfSpeech() {}

  @Override
  public void onRmsChanged(float f) {
    if (current() && !cancelled) owner.level(Math.max(0, Math.min(1, (f + 2) / 12)));
  }

  @Override
  public void onBufferReceived(byte[] b) {}

  @Override
  public void onEndOfSpeech() {
    recording = false;
    state("…");
  }

  @Override
  public void onError(int error) {
    fail(
        switch (error) {
          case SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
              "No speech detected. Try again.";
          case SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                  SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
              "Download an offline language in your phone's speech settings, or select Godseye.";
          default -> "Offline recognition failed (" + error + "). Try again or select Godseye.";
        });
  }

  @Override
  public void onResults(Bundle result) {
    ArrayList<String> text = result.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
    complete(text == null || text.isEmpty() ? "" : text.get(0));
  }

  @Override
  public void onPartialResults(Bundle b) {}

  @Override
  public void onEvent(int n, Bundle b) {}
}
