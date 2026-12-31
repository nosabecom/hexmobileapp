package dev.nosa.hex;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Private persistent event spool that batches Android post-insertion corrections, manual history
 * corrections, and offline dictations to Godseye's authenticated POST /logs/events endpoint.
 */
final class TrainingLogger {
  private static final String SPOOL_NAME = "training-events-spool.jsonl";
  private static final int MAX_SPOOL_LINES = 1000;
  private static final int MAX_BATCH_SIZE = 100;
  private static final Object FILE_LOCK = new Object();
  private static boolean flushing;
  private static long lastFlushAttemptMs;

  private static String utcNowIso() {
    SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
    fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
    return fmt.format(new Date());
  }

  private static String machineName() {
    String model = Build.MODEL == null ? "android" : Build.MODEL.trim();
    return model.isEmpty() ? "android" : ("android-" + model.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", ""));
  }

  static void logCorrection(
      Context context,
      String transcriptionId,
      long historyId,
      String appPackage,
      String trigger,
      String rawText,
      String insertedText,
      String correctedText,
      String before,
      String after,
      long editDelayMs,
      double similarity) {
    if (context == null || !Prefs.trainingLogEnabled(context)) return;
    if (insertedText == null || correctedText == null) return;
    String ins = insertedText.trim();
    String cor = correctedText.trim();
    if (ins.isEmpty() || cor.isEmpty() || ins.equals(cor)) return;
    try {
      JSONObject ev = new JSONObject();
      ev.put("event_type", "client_correction");
      ev.put("client_event_id", "android:corr:" + UUID.randomUUID().toString());
      ev.put("ts", utcNowIso());
      ev.put("machine", machineName());
      ev.put("client", "hex-mobile");
      if (transcriptionId != null && !transcriptionId.isBlank()) {
        ev.put("transcription_id", transcriptionId);
      }
      if (historyId >= 0) ev.put("history_id", historyId);
      if (appPackage != null && !appPackage.isBlank()) ev.put("app", appPackage);
      ev.put("trigger", trigger == null ? "auto_edit" : trigger);
      if (rawText != null && !rawText.isBlank()) ev.put("raw_text", rawText);
      ev.put("inserted_text", ins);
      ev.put("corrected_text", cor);
      if (before != null && !before.isEmpty()) ev.put("before", before);
      if (after != null && !after.isEmpty()) ev.put("after", after);
      if (editDelayMs >= 0) ev.put("edit_delay_ms", editDelayMs);
      if (similarity >= 0) ev.put("similarity", similarity);
      enqueue(context.getApplicationContext(), ev);
      flushInBackground(context.getApplicationContext(), true);
    } catch (Exception ignored) {
      // Logging must never disrupt dictation.
    }
  }

  static void logOfflineTranscription(
      Context context,
      long historyId,
      String rawText,
      String finalText,
      String mode,
      String engine,
      String appPackage) {
    if (context == null || !Prefs.trainingLogEnabled(context)) return;
    if (rawText == null || rawText.isBlank()) return;
    try {
      JSONObject ev = new JSONObject();
      ev.put("event_type", "client_transcription");
      String idPart = historyId >= 0 ? Long.toString(historyId) : UUID.randomUUID().toString();
      ev.put("client_event_id", "android:offline:" + idPart + ":" + System.currentTimeMillis());
      ev.put("ts", utcNowIso());
      ev.put("recorded_at_ms", System.currentTimeMillis());
      ev.put("machine", machineName());
      ev.put("client", "hex-mobile");
      ev.put("asr_model", engine == null ? "on-device" : engine);
      ev.put("mode", mode == null ? "" : mode);
      if (appPackage != null && !appPackage.isBlank()) ev.put("app", appPackage);
      ev.put("raw_text", rawText);
      ev.put("final_text", finalText == null ? rawText : finalText);
      enqueue(context.getApplicationContext(), ev);
      flushInBackground(context.getApplicationContext(), false);
    } catch (Exception ignored) {
    }
  }

  static int pendingCount(Context context) {
    if (context == null) return 0;
    synchronized (FILE_LOCK) {
      return readLines(spoolFile(context.getApplicationContext())).size();
    }
  }

  static void flushInBackground(Context context) {
    flushInBackground(context, false);
  }

  static void flushInBackground(Context context, boolean force) {
    if (context == null || !Prefs.trainingLogEnabled(context)) return;
    Context app = context.getApplicationContext();
    if (Prefs.endpoint(app).isBlank() || Prefs.token(app).isBlank()) return;
    long now = SystemClock.elapsedRealtime();
    synchronized (TrainingLogger.class) {
      if (flushing) return;
      if (!force && now - lastFlushAttemptMs < 15000L) return;
      flushing = true;
      lastFlushAttemptMs = now;
    }
    new Thread(
            () -> {
              try {
                flushSync(app);
              } finally {
                synchronized (TrainingLogger.class) {
                  flushing = false;
                }
              }
            },
            "hex-log-flush")
        .start();
  }

  private static void flushSync(Context app) {
    while (true) {
      List<String> lines;
      synchronized (FILE_LOCK) {
        lines = readLines(spoolFile(app));
      }
      if (lines.isEmpty()) return;
      int take = Math.min(MAX_BATCH_SIZE, lines.size());
      JSONArray batch = new JSONArray();
      for (int i = 0; i < take; i++) {
        try {
          batch.put(new JSONObject(lines.get(i)));
        } catch (Exception ignored) {
        }
      }
      if (batch.length() == 0) {
        dropHead(app, take);
        continue;
      }
      try {
        JSONObject payload = new JSONObject();
        payload.put("events", batch);
        RemoteTranscriber.uploadLogEvents(app, payload.toString());
        dropHead(app, take);
      } catch (Exception ignored) {
        // Server unreachable or offline — keep spooled lines for next attempt.
        return;
      }
    }
  }

  private static File spoolFile(Context app) {
    return new File(app.getFilesDir(), SPOOL_NAME);
  }

  private static void enqueue(Context app, JSONObject event) {
    synchronized (FILE_LOCK) {
      File file = spoolFile(app);
      List<String> lines = readLines(file);
      lines.add(event.toString());
      if (lines.size() > MAX_SPOOL_LINES) {
        lines = new ArrayList<>(lines.subList(lines.size() - MAX_SPOOL_LINES, lines.size()));
      }
      writeLines(file, lines);
    }
  }

  private static void dropHead(Context app, int count) {
    synchronized (FILE_LOCK) {
      File file = spoolFile(app);
      List<String> lines = readLines(file);
      if (count >= lines.size()) {
        file.delete();
      } else {
        writeLines(file, lines.subList(count, lines.size()));
      }
    }
  }

  private static List<String> readLines(File file) {
    List<String> lines = new ArrayList<>();
    if (!file.exists()) return lines;
    try (BufferedReader reader =
        new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) {
        String trimmed = line.trim();
        if (!trimmed.isEmpty()) lines.add(trimmed);
      }
    } catch (IOException ignored) {
    }
    return lines;
  }

  private static void writeLines(File file, List<String> lines) {
    File tmp = new File(file.getParentFile(), SPOOL_NAME + ".tmp");
    try (BufferedWriter writer =
        new BufferedWriter(new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8))) {
      for (String line : lines) {
        writer.write(line);
        writer.newLine();
      }
      writer.flush();
      if (!tmp.renameTo(file)) {
        try (FileOutputStream out = new FileOutputStream(file)) {
          for (String line : lines) {
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
          }
        }
        tmp.delete();
      }
    } catch (IOException ignored) {
      tmp.delete();
    }
  }
}
