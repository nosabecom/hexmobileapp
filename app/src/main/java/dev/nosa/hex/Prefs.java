package dev.nosa.hex;

import android.content.Context;
import android.content.SharedPreferences;

final class Prefs {
  static SharedPreferences get(Context c) {
    return c.getSharedPreferences("hex", Context.MODE_PRIVATE);
  }

  static boolean local(Context c) {
    return get(c).getBoolean("local", true);
  }

  static boolean keepScreenOn(Context c) {
    return get(c).getBoolean("keepScreenOn", true);
  }

  static String endpoint(Context c) {
    return get(c).getString("endpoint", "");
  }

  static String token(Context c) {
    return get(c).getString("token", "");
  }

  /** The server's active model as last reported, for display; empty until a server reports one. */
  static String model(Context c) {
    return get(c).getString("model", "");
  }

  /** True when this endpoint predates the shared active model and must be told which one to use. */
  static boolean needsModelHeader(Context c) {
    String endpoint = endpoint(c);
    return !endpoint.isBlank() && endpoint.equals(get(c).getString("modelHeaderEndpoint", ""));
  }

  static int bubbleSize(Context c) {
    return Math.max(75, Math.min(150, get(c).getInt("bubbleSize", 100)));
  }

  static int bubbleTransparency(Context c) {
    return Math.max(0, Math.min(70, get(c).getInt("bubbleTransparency", 30)));
  }

  static String transcriptStyle(Context c) {
    String style = get(c).getString("transcriptStyle", "clean");
    return "verbatim".equals(style) ? "verbatim" : "clean";
  }

  static boolean autoLanguage(Context c) {
    return get(c).getBoolean("autoLanguage", false);
  }

  static boolean postprocessEnabled(Context c) {
    return get(c).getBoolean("postprocessEnabled", true);
  }

  static boolean postprocessAi(Context c) {
    return get(c).getBoolean("postprocessAi", true);
  }

  static String postprocessStyle(Context c) {
    String style = get(c).getString("postprocessStyle", "natural");
    return ("light".equals(style) || "polished".equals(style)) ? style : "natural";
  }

  static boolean contextAware(Context c) {
    return get(c).getBoolean("postprocessContext", true);
  }

  static boolean trainingLogEnabled(Context c) {
    return get(c).getBoolean("trainingLogEnabled", false);
  }
}
