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
