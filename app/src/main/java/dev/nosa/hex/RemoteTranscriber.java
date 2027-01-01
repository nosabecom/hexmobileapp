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
    String server = Prefs.endpoint(app);
    String key = server + "/" + Prefs.model(app);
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
                  addModelHeader(app, conn);
                  JSONObject response = new JSONObject(read(conn));
                  saveModel(app, server, modelId(response, "model"));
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

  /** Normally omitted, so the server uses the one model shared by every device. */
  private static void addModelHeader(Context c, HttpURLConnection conn) {
    String model = Prefs.model(c);
    if (Prefs.needsModelHeader(c) && !model.isEmpty())
      conn.setRequestProperty("X-Hex-Model", model);
  }

  private static String modelId(JSONObject json, String key) {
    String id = json.isNull(key) ? "" : json.optString(key, "");
    return id.matches("[a-z0-9_]+") ? id : "";
  }

  private static void saveModel(Context c, String server, String id) {
    // Ignore an answer from a server the user has since switched away from.
    if (id.isEmpty() || id.equals(Prefs.model(c)) || !server.equals(Prefs.endpoint(c))) return;
    Prefs.get(c).edit().putString("model", id).apply();
  }

  private static void saveModelSharing(Context c, String server, boolean shared) {
    if (!server.equals(Prefs.endpoint(c)) || shared != Prefs.needsModelHeader(c)) return;
    var edit = Prefs.get(c).edit();
    if (shared) edit.remove("modelHeaderEndpoint");
    else edit.putString("modelHeaderEndpoint", server);
    edit.apply();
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
    String server = Prefs.endpoint(c);
    HttpURLConnection conn = connect(c, "/models");
    try {
      JSONObject response = new JSONObject(read(conn));
      org.json.JSONArray models = response.getJSONArray("models");
      boolean shared = response.has("active_model");
      String active = modelId(response, "active_model");
      for (int i = 0; !shared && i < models.length(); i++) {
        JSONObject model = models.optJSONObject(i);
        if (model != null && model.optBoolean("loaded")) active = modelId(model, "id");
      }
      saveModelSharing(c, server, shared);
      saveModel(c, server, active);
      return models;
    } finally {
      conn.disconnect();
    }
  }

  /**
   * Switches the model for every device. Call this only when the user picks one: it makes the
   * server unload the current model.
   */
  static void setActiveModel(Context c, String id) throws Exception {
    if (!id.matches("[a-z0-9_]+")) throw new IOException("Invalid model");
    String server = Prefs.endpoint(c);
    HttpURLConnection conn = connect(c, "/models/active");
    boolean shared;
    try {
      byte[] body = new JSONObject().put("model", id).toString().getBytes(StandardCharsets.UTF_8);
      conn.setRequestMethod("PUT");
      conn.setReadTimeout(180000);
      conn.setDoOutput(true);
      conn.setRequestProperty("Content-Type", "application/json");
      // An older server answers 404 without reading the body, so this socket can't be reused.
      conn.setRequestProperty("Connection", "close");
      conn.setFixedLengthStreamingMode(body.length);
      try (OutputStream out = conn.getOutputStream()) {
        out.write(body);
      }
      shared = conn.getResponseCode() != 404;
      if (shared) read(conn);
    } finally {
      conn.disconnect();
    }
    if (!shared) prepareModel(c, id);
    saveModelSharing(c, server, shared);
    saveModel(c, server, id);
  }

  /** How servers without /models/active switch models. */
  private static void prepareModel(Context c, String id) throws Exception {
    HttpURLConnection conn = connect(c, "/prepare");
    try {
      conn.setRequestMethod("POST");
      conn.setReadTimeout(180000);
      conn.setRequestProperty("X-Hex-Model", id);
      read(conn);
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
    String server = Prefs.endpoint(c);
    HttpURLConnection conn = connect(c, "/health");
    try {
      JSONObject json = new JSONObject(read(conn));
      boolean shared = json.has("active_model");
      String active = modelId(json, shared ? "active_model" : "model");
      saveModelSharing(c, server, shared);
      saveModel(c, server, active);
      String summary = "Connected · " + (active.isEmpty() ? "no model loaded" : active);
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
    return transcribe(c, wav, Prefs.model(c));
  }

  static String transcribe(Context c, byte[] wav, String model) throws Exception {
    return transcribeDetailed(c, wav, model).text();
  }

  static TranscriptResult transcribeDetailed(Context c, byte[] wav, String model) throws Exception {
    return transcribeDetailed(c, wav, model, "", "");
  }

  /**
   * {@code model} is only the name the caller showed when recording began. It is never sent: another
   * device may have switched since, and sending it would switch everyone back.
   */
  static TranscriptResult transcribeDetailed(
      Context c, byte[] wav, String model, String contextBefore, String contextAfter)
      throws Exception {
    String server = Prefs.endpoint(c);
    HttpURLConnection conn = connect(c, "/transcribe");
    try {
      conn.setRequestMethod("POST");
      addModelHeader(c, conn);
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
      if (response.has("model")) saveModelSharing(c, server, true);
      saveModel(c, server, modelId(response, "model"));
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
