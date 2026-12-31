package dev.nosa.hex;

import android.content.Context;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

final class RemoteTranscriber {
  record TranscriptResult(
      String text,
      String rawText,
      boolean postprocessed,
      String backend,
      String error,
      String transcriptionId) {
    TranscriptResult(
        String text, String rawText, boolean postprocessed, String backend, String error) {
      this(text, rawText, postprocessed, backend, error, "");
    }
  }

  private static boolean preparing;
  private static long lastPrepare;
  private static String preparedKey = "";

  static synchronized void prepareInBackground(Context context) {
    Customizations.syncInBackground(context);
    ScriptTransforms.prewarmInBackground(context);
    if (Prefs.local(context) || Prefs.endpoint(context).isBlank()) return;
    Context app = context.getApplicationContext();
    String model = Prefs.get(app).getString("model", "parakeet_unified_en");
    String key = Prefs.endpoint(app) + "/" + model;
    long now = android.os.SystemClock.elapsedRealtime();
    if (preparing || (key.equals(preparedKey) && now - lastPrepare < 15000)) return;
    preparing = true;
    preparedKey = key;
    lastPrepare = now;
    new Thread(
            () -> {
              boolean success = false;
              try {
                HttpURLConnection conn = connect(app, "/prepare");
                try {
                  conn.setRequestMethod("POST");
                  conn.setRequestProperty("X-Hex-Model", model);
                  read(conn);
                  success = true;
                } finally {
                  conn.disconnect();
                }
              } catch (Exception ignored) {
                // A preflight must never delay recording or present an error over another app.
              } finally {
                synchronized (RemoteTranscriber.class) {
                  preparing = false;
                  if (!success) lastPrepare = 0;
                }
              }
            },
            "hex-prepare")
        .start();
  }

  private static HttpURLConnection connect(Context c, String path) throws Exception {
    if (Prefs.endpoint(c).isBlank())
      throw new IOException("Configure your Godseye URL in Hex first.");
    URL url = new URI(Prefs.endpoint(c) + path).toURL();
    if (!url.getProtocol().equals("https")
        && !(url.getProtocol().equals("http")
            && java.util.Set.of("127.0.0.1", "localhost", "10.0.2.2").contains(url.getHost())))
      throw new IOException("Use HTTPS for your server.");
    HttpURLConnection conn = (HttpURLConnection) url.openConnection();
    conn.setInstanceFollowRedirects(false);
    conn.setConnectTimeout(10000);
    conn.setReadTimeout(90000);
    conn.setRequestProperty("Authorization", "Bearer " + Prefs.token(c));
    conn.setRequestProperty("X-Hex-Client", "android-hex-mobile");
    return conn;
  }

  static org.json.JSONArray models(Context c) throws Exception {
    HttpURLConnection conn = connect(c, "/models");
    try {
      return new JSONObject(read(conn)).getJSONArray("models");
    } finally {
      conn.disconnect();
    }
  }

  static void download(Context c, String id) throws Exception {
    if (!id.matches("[a-z0-9_]+")) throw new IOException("Invalid model");
    HttpURLConnection conn = connect(c, "/models/" + id + "/download");
    try {
      conn.setRequestMethod("POST");
      read(conn);
    } finally {
      conn.disconnect();
    }
  }

  static String health(Context c) throws Exception {
    HttpURLConnection conn = connect(c, "/health");
    try {
      JSONObject json = new JSONObject(read(conn));
      String summary = "Connected · " + json.getString("model");
      if (json.optBoolean("postprocess_ready")) {
        String provider = json.optString("postprocess_provider", "");
        if (!provider.isEmpty()) summary += " · AI cleanup (" + provider + ")";
      }
      return summary;
    } finally {
      conn.disconnect();
    }
  }

  static JSONObject postprocessConfig(Context c) throws Exception {
    HttpURLConnection conn = connect(c, "/postprocess");
    try {
      return new JSONObject(read(conn));
    } finally {
      conn.disconnect();
    }
  }

  static JSONObject updatePostprocessConfig(Context c, JSONObject config) throws Exception {
    HttpURLConnection conn = connect(c, "/postprocess");
    try {
      byte[] body = config.toString().getBytes(StandardCharsets.UTF_8);
      conn.setRequestMethod("PUT");
      conn.setDoOutput(true);
      conn.setRequestProperty("Content-Type", "application/json");
      conn.setFixedLengthStreamingMode(body.length);
      try (OutputStream out = conn.getOutputStream()) {
        out.write(body);
      }
      return new JSONObject(read(conn));
    } finally {
      conn.disconnect();
    }
  }

  static JSONObject postprocess(Context c, String text, String style) throws Exception {
    HttpURLConnection conn = connect(c, "/postprocess");
    try {
      JSONObject payload = new JSONObject();
      payload.put("text", text);
      if (style != null && !style.isBlank()) payload.put("style", style);
      byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
      conn.setRequestMethod("POST");
      conn.setDoOutput(true);
      conn.setRequestProperty("Content-Type", "application/json");
      conn.setFixedLengthStreamingMode(body.length);
      try (OutputStream out = conn.getOutputStream()) {
        out.write(body);
      }
      return new JSONObject(read(conn));
    } finally {
      conn.disconnect();
    }
  }

  static TranscriptResult postprocessDetailed(Context c, String text, String style)
      throws Exception {
    JSONObject response = postprocess(c, text, style);
    String cleaned = response.optString("text", text);
    String raw = response.has("raw_text") ? response.optString("raw_text", text) : text;
    boolean postprocessed = response.optBoolean("postprocessed", false);
    String backend = response.optString("backend", "");
    String error = response.isNull("error") ? null : response.optString("error", null);
    if (error != null && error.isBlank()) error = null;
    return new TranscriptResult(cleaned, raw, postprocessed, backend, error);
  }

  static void pullPostprocessModel(Context c, String model) throws Exception {
    HttpURLConnection conn = connect(c, "/postprocess/pull");
    try {
      JSONObject payload = new JSONObject();
      payload.put("model", model);
      byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
      conn.setRequestMethod("POST");
      conn.setDoOutput(true);
      conn.setRequestProperty("Content-Type", "application/json");
      conn.setFixedLengthStreamingMode(body.length);
      try (OutputStream out = conn.getOutputStream()) {
        out.write(body);
      }
      read(conn);
    } finally {
      conn.disconnect();
    }
  }

  static void syncCustomizations(Context c) throws Exception {
    String server = Prefs.endpoint(c);
    HttpURLConnection conn = connect(c, "/customizations");
    try {
      Customizations.accept(c, new JSONObject(read(conn)), server);
    } finally {
      conn.disconnect();
    }
  }

  static void uploadLogEvents(Context c, String jsonBody) throws Exception {
    HttpURLConnection conn = connect(c, "/logs/events");
    try {
      byte[] body = jsonBody.getBytes(StandardCharsets.UTF_8);
      conn.setRequestMethod("POST");
      conn.setDoOutput(true);
      conn.setRequestProperty("Content-Type", "application/json");
      conn.setFixedLengthStreamingMode(body.length);
      try (OutputStream out = conn.getOutputStream()) {
        out.write(body);
      }
      read(conn);
    } finally {
      conn.disconnect();
    }
  }

  static String transcribe(Context c, byte[] wav) throws Exception {
    return transcribe(c, wav, Prefs.get(c).getString("model", "parakeet_unified_en"));
  }

  static String transcribe(Context c, byte[] wav, String model) throws Exception {
    return transcribeDetailed(c, wav, model).text();
  }

  static TranscriptResult transcribeDetailed(Context c, byte[] wav, String model) throws Exception {
    return transcribeDetailed(c, wav, model, "", "");
  }

  static TranscriptResult transcribeDetailed(
      Context c, byte[] wav, String model, String contextBefore, String contextAfter)
      throws Exception {
    String server = Prefs.endpoint(c);
    HttpURLConnection conn = connect(c, "/transcribe");
    try {
      conn.setRequestMethod("POST");
      conn.setRequestProperty("X-Hex-Model", model);
      conn.setRequestProperty("X-Hex-Transcript-Style", Prefs.transcriptStyle(c));
      conn.setRequestProperty("X-Hex-Language", Prefs.autoLanguage(c) ? "auto" : "en");
      boolean ai = Prefs.postprocessEnabled(c) && Prefs.postprocessAi(c);
      conn.setRequestProperty("X-Hex-Postprocess", ai ? "1" : "0");
      if (ai) {
        conn.setRequestProperty("X-Hex-Postprocess-Style", Prefs.postprocessStyle(c));
        if (Prefs.contextAware(c)) {
          if (contextBefore != null && !contextBefore.isEmpty()) {
            conn.setRequestProperty(
                "X-Hex-Context-Before",
                android.util.Base64.encodeToString(
                    contextBefore.getBytes(StandardCharsets.UTF_8), android.util.Base64.NO_WRAP));
          }
          if (contextAfter != null && !contextAfter.isEmpty()) {
            conn.setRequestProperty(
                "X-Hex-Context-After",
                android.util.Base64.encodeToString(
                    contextAfter.getBytes(StandardCharsets.UTF_8), android.util.Base64.NO_WRAP));
          }
        }
      }
      if (Customizations.enabled(c)) {
        String rev = Customizations.revision(c);
        if (!rev.isEmpty()) conn.setRequestProperty("X-Hex-Customizations-Revision", rev);
      }
      conn.setDoOutput(true);
      conn.setRequestProperty("Content-Type", "audio/wav");
      conn.setFixedLengthStreamingMode(wav.length);
      try (OutputStream out = conn.getOutputStream()) {
        out.write(wav);
      }
      JSONObject response = new JSONObject(read(conn));
      JSONObject settings = response.optJSONObject("customizations");
      if (settings != null && Customizations.enabled(c)) {
        try { Customizations.accept(c, settings, server); }
        catch (org.json.JSONException ignored) { /* Keep the last valid snapshot. */ }
      }
      String text = response.getString("text");
      String raw = response.has("raw_text") ? response.optString("raw_text", text) : text;
      boolean postprocessed = response.optBoolean("postprocessed", false);
      String backend = response.optString("postprocess_backend", "");
      String error = response.isNull("postprocess_error") ? null : response.optString("postprocess_error", null);
      if (error != null && error.isBlank()) error = null;
      String transcriptionId = response.optString("transcription_id", "");
      return new TranscriptResult(text, raw, postprocessed, backend, error, transcriptionId);
    } finally {
      conn.disconnect();
    }
  }

  private static String read(HttpURLConnection conn) throws Exception {
    if (conn.getResponseCode() != 200)
      throw new IOException(
          "Server returned " + conn.getResponseCode() + ". Check the server and access token.");
    try (InputStream in = conn.getInputStream()) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[4096];
      int n;
      while ((n = in.read(buf)) != -1) {
        if (out.size() + n > 1024 * 1024) throw new IOException("Server response too large.");
        out.write(buf, 0, n);
      }
      return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
  }
}
