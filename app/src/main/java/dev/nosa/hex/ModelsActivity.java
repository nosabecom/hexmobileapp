package dev.nosa.hex;

import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.*;
import android.view.WindowInsets;
import android.widget.*;
import org.json.*;

/** A live catalog from the selected host; installed and active are distinct states. */
public class ModelsActivity extends HexActivity {
  private LinearLayout rows;
  private TextView status, cleanupSummary;
  private final Handler handler = new Handler(Looper.getMainLooper());
  private boolean visible, loading, switching;
  private String rendered = "";
  private final Runnable refresh = () -> load();

  int dp(int n) {
    return (int) (n * getResources().getDisplayMetrics().density);
  }

  TextView text(String value, int size, int color) {
    TextView t = new TextView(this);
    t.setText(value);
    t.setTextSize(size);
    t.setTextColor(color);
    t.setPadding(0, dp(7), 0, dp(7));
    return t;
  }

  @Override
  public void onCreate(Bundle b) {
    super.onCreate(b);
    ScrollView scroll = new ScrollView(this);
    scroll.setBackgroundColor(0xff151515);
    LinearLayout column = new LinearLayout(this);
    column.setOrientation(LinearLayout.VERTICAL);
    column.setPadding(dp(24), dp(20), dp(24), dp(32));
    scroll.addView(column);
    setContentView(scroll);
    scroll.setOnApplyWindowInsetsListener(
        (v, i) -> {
          var bars = i.getInsets(WindowInsets.Type.systemBars());
          v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
          return i;
        });
    TextView back = text("‹   Hex", 16, 0xffa7bfff);
    back.setOnClickListener(v -> finish());
    column.addView(back);
    TextView title = text("Transcription models", 30, Color.WHITE);
    title.setTypeface(null, Typeface.BOLD);
    column.addView(title);
    column.addView(text("Choose the voice behind your words.", 16, 0xffaaaaaa));
    column.addView(text("ON YOUR SERVER", 12, 0xffaaaaaa));
    status = text("Connecting…", 14, 0xffa7bfff);
    column.addView(status);
    rows = new LinearLayout(this);
    rows.setOrientation(LinearLayout.VERTICAL);
    column.addView(rows);
    column.addView(text("POST-PROCESSING MODEL", 12, 0xffaaaaaa));
    LinearLayout cleanupCard = new LinearLayout(this);
    cleanupCard.setOrientation(LinearLayout.VERTICAL);
    cleanupCard.setPadding(dp(18), dp(12), dp(18), dp(14));
    GradientDrawable cleanupBg = new GradientDrawable();
    cleanupBg.setColor(0xff171717);
    cleanupBg.setCornerRadius(dp(14));
    cleanupBg.setStroke(dp(1), 0xff303030);
    cleanupCard.setBackground(cleanupBg);
    LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-1, -2);
    cp.bottomMargin = dp(12);
    column.addView(cleanupCard, cp);
    TextView cleanupTitle = text("Transcript cleanup AI", 18, Color.WHITE);
    cleanupTitle.setTypeface(null, Typeface.BOLD);
    cleanupCard.addView(cleanupTitle);
    cleanupSummary = text("Checking cleanup model…", 14, 0xffaaaaaa);
    cleanupCard.addView(cleanupSummary);
    Button manageCleanup = new Button(this);
    manageCleanup.setAllCaps(false);
    manageCleanup.setText("Choose or download cleanup model");
    manageCleanup.setOnClickListener(
        v -> startActivity(new android.content.Intent(this, CleanupActivity.class)));
    cleanupCard.addView(manageCleanup);
    column.addView(
        text(
            "Downloads stay on your server. This first build transcribes after you stop recording;"
                + " live streaming is not yet enabled. Published desktop speed and accuracy figures"
                + " are not phone benchmarks.",
            13,
            0xff999999));
  }

  @Override
  public void onResume() {
    super.onResume();
    visible = true;
    load();
  }

  @Override
  public void onPause() {
    visible = false;
    handler.removeCallbacks(refresh);
    super.onPause();
  }

  void load() {
    if (loading || !visible) return;
    loading = true;
    new Thread(
            () -> {
              try {
                JSONArray models = RemoteTranscriber.models(this);
                JSONObject pp = null;
                try {
                  pp = RemoteTranscriber.postprocessConfig(this);
                } catch (Exception ignored) {
                }
                final JSONObject ppFinal = pp;
                runOnUiThread(
                    () -> {
                      if (visible) {
                        render(models);
                        renderCleanupSummary(ppFinal);
                      }
                    });
              } catch (Exception e) {
                runOnUiThread(
                    () ->
                        status.setText(
                            "Cannot reach your server. Save its URL and token in Hex settings, and"
                                + " check Tailscale."));
              } finally {
                runOnUiThread(
                    () -> {
                      loading = false;
                      if (visible) handler.postDelayed(refresh, 3000);
                    });
              }
            })
        .start();
  }

  void renderCleanupSummary(JSONObject pp) {
    if (cleanupSummary == null) return;
    if (!Prefs.postprocessEnabled(this)) {
      cleanupSummary.setText("Cleanup is turned off on this phone.");
      return;
    }
    if (!Prefs.postprocessAi(this)) {
      cleanupSummary.setText("Using built-in rule cleanup only.");
      return;
    }
    if (pp != null && pp.optBoolean("ai_configured", false)) {
      cleanupSummary.setText(
          "Active: "
              + pp.optString("model", "")
              + " ("
              + pp.optString("provider", "")
              + ") · style: "
              + Prefs.postprocessStyle(this));
    } else {
      cleanupSummary.setText("No AI cleanup model active yet (using rules fallback).");
    }
  }

  void render(JSONArray models) {
    String key =
        models.toString()
            + Prefs.model(this)
            + Prefs.local(this)
            + Prefs.transcriptStyle(this)
            + Prefs.autoLanguage(this);
    if (switching || key.equals(rendered)) return;
    rendered = key;
    rows.removeAllViews();
    status.setText("Connected · the active model is shared by all your devices");
    for (int i = 0; i < models.length(); i++) {
      JSONObject m = models.optJSONObject(i);
      if (m == null) continue;
      String id = m.optString("id");
      boolean installed = m.optBoolean("installed"),
          active = id.equals(Prefs.model(this)) && !Prefs.local(this);
      LinearLayout card = new LinearLayout(this);
      card.setOrientation(LinearLayout.VERTICAL);
      card.setPadding(dp(18), dp(12), dp(18), dp(14));
      GradientDrawable bg = new GradientDrawable();
      bg.setColor(active ? 0xff2c2c2c : 0xff171717);
      bg.setCornerRadius(dp(14));
      bg.setStroke(dp(1), active ? 0xffa7bfff : 0xff303030);
      card.setBackground(bg);
      LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
      p.bottomMargin = dp(12);
      rows.addView(card, p);
      TextView name = text(m.optString("name"), 20, Color.WHITE);
      name.setTypeface(null, Typeface.BOLD);
      card.addView(name);
      card.addView(text(m.optString("detail"), 14, 0xffaaaaaa));
      double mb = m.optLong("bytes") / 1e6;
      String size =
          mb >= 1000
              ? String.format(java.util.Locale.US, "%.1f GB", mb / 1000)
              : String.format(java.util.Locale.US, "%.0f MB", mb);
      String progress = m.isNull("download") ? "" : m.optString("download");
      card.addView(
          text(
              size
                  + "  ·  "
                  + (installed ? "Installed" : progress.isBlank() ? "Not downloaded" : progress),
              14,
              0xffbbbbbb));
      Button action = new Button(this);
      action.setAllCaps(false);
      action.setText(active ? "●  Active" : installed ? "Use" : "Download");
      action.setEnabled(!active && !progress.startsWith("Downloading"));
      card.addView(action);
      JSONArray styles = m.optJSONArray("transcript_styles");
      boolean supportsStyles = styles != null && styles.length() > 1;
      boolean supportsAutoLang = m.optBoolean("auto_language", false);
      if (active && (supportsStyles || supportsAutoLang)) {
        if (supportsStyles) {
          Switch clean = new Switch(this);
          clean.setText("Clean transcript");
          clean.setTextColor(Color.WHITE);
          clean.setPadding(0, dp(10), 0, dp(2));
          clean.setChecked("clean".equals(Prefs.transcriptStyle(this)));
          card.addView(clean);
          card.addView(
              text(
                  "Removes filler words and false starts. Turn off for verbatim.",
                  13,
                  0xffaaaaaa));
          clean.setOnCheckedChangeListener(
              (b, checked) -> {
                Prefs.get(this)
                    .edit()
                    .putString("transcriptStyle", checked ? "clean" : "verbatim")
                    .apply();
                render(models);
              });
        }
        if (supportsAutoLang) {
          Switch autoLang = new Switch(this);
          autoLang.setText("Auto-detect language");
          autoLang.setTextColor(Color.WHITE);
          autoLang.setPadding(0, dp(6), 0, dp(2));
          autoLang.setChecked(Prefs.autoLanguage(this));
          card.addView(autoLang);
          card.addView(
              text(
                  "Detects across 14 supported languages. Turn off to force English.",
                  13,
                  0xffaaaaaa));
          autoLang.setOnCheckedChangeListener(
              (b, checked) -> {
                Prefs.get(this).edit().putBoolean("autoLanguage", checked).apply();
                render(models);
              });
        }
      }
      action.setOnClickListener(
          v -> {
            if (installed) {
              if (switching) return;
              switching = true;
              action.setEnabled(false);
              action.setText("Switching…");
              new Thread(
                      () -> {
                        boolean switched = false;
                        try {
                          RemoteTranscriber.setActiveModel(this, id);
                          Prefs.get(this).edit().putBoolean("local", false).apply();
                          switched = true;
                        } catch (Exception ignored) {
                        }
                        final boolean done = switched;
                        runOnUiThread(
                            () -> {
                              switching = false;
                              rendered = "";
                              if (!visible) return;
                              if (!done)
                                Toast.makeText(
                                        this,
                                        "Could not switch models. Check the connection.",
                                        Toast.LENGTH_LONG)
                                    .show();
                              render(models);
                              handler.removeCallbacks(refresh);
                              load();
                            });
                      })
                  .start();
            } else {
              action.setEnabled(false);
              action.setText("Starting download…");
              new Thread(
                      () -> {
                        try {
                          RemoteTranscriber.download(this, id);
                        } catch (Exception e) {
                          runOnUiThread(
                              () ->
                                  Toast.makeText(
                                          this,
                                          "Download could not start. Check the connection.",
                                          Toast.LENGTH_LONG)
                                      .show());
                        }
                        runOnUiThread(
                            () -> {
                              handler.removeCallbacks(refresh);
                              load();
                            });
                      })
                  .start();
            }
          });
    }
  }
}
