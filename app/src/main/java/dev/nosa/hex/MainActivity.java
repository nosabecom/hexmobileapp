package dev.nosa.hex;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.*;
import android.provider.Settings;
import android.speech.SpeechRecognizer;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import java.net.URI;

public class MainActivity extends HexActivity {
  private LinearLayout column;
  private LinearLayout retryBanner;
  private TextView status, retryErrorLabel;
  private Button retryAiButton;
  private EditText endpoint, token;
  private Switch local;
  static volatile String pendingTranscript, lastTranscript;
  static volatile String lastRawTranscript, lastCleanupError;
  static volatile String lastMode = "";
  static volatile long lastHistoryId = -1;

  static String recoveryTranscript() {
    return pendingTranscript != null ? pendingTranscript : lastTranscript;
  }

  static void recordLastDictation(String raw, String cleanupError, String mode, long historyId) {
    lastRawTranscript = (raw == null || raw.isBlank()) ? null : raw;
    lastCleanupError = (cleanupError == null || cleanupError.isBlank()) ? null : cleanupError;
    lastMode = mode == null ? "" : mode;
    lastHistoryId = historyId;
  }

  static void updateAfterAiRetry(
      long historyId, String previousText, String newText, String newMode, String newError) {
    boolean matchesLast =
        (historyId >= 0 && historyId == lastHistoryId)
            || (previousText != null && previousText.equals(lastTranscript));
    if (matchesLast) {
      lastTranscript = newText;
      lastMode = newMode == null ? "" : newMode;
      lastCleanupError = (newError == null || newError.isBlank()) ? null : newError;
    }
    if (pendingTranscript != null && pendingTranscript.equals(previousText)) {
      pendingTranscript = newText;
    }
    BubbleService svc = BubbleService.instance;
    if (svc != null) {
      new Handler(Looper.getMainLooper()).post(svc::refreshRecovery);
    }
  }

  static void clearLastDictationMetadata() {
    lastRawTranscript = lastCleanupError = null;
    lastMode = "";
    lastHistoryId = -1;
  }

  static void copyTranscript(Context context, String text) {
    ClipData clip = ClipData.newPlainText("Hex transcript", text);
    android.os.PersistableBundle extras = new android.os.PersistableBundle();
    extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
    clip.getDescription().setExtras(extras);
    context.getSystemService(ClipboardManager.class).setPrimaryClip(clip);
  }

  private void clearRecovery() {
    pendingTranscript = lastTranscript = null;
    clearLastDictationMetadata();
    if (BubbleService.instance != null) BubbleService.instance.refreshRecovery();
    refreshRetryBanner();
  }

  int dp(int n) {
    return (int) (n * getResources().getDisplayMetrics().density);
  }

  @Override
  public void onCreate(Bundle state) {
    super.onCreate(state);
    ScrollView scroll = new ScrollView(this);
    column = new LinearLayout(this);
    column.setOrientation(LinearLayout.VERTICAL);
    column.setPadding(dp(24), dp(32), dp(24), dp(32));
    scroll.addView(column);
    scroll.setBackgroundColor(Color.rgb(21, 21, 21));
    scroll.setOnApplyWindowInsetsListener(
        (v, insets) -> {
          var i = insets.getInsets(WindowInsets.Type.systemBars());
          v.setPadding(i.left, i.top, i.right, i.bottom);
          return insets;
        });
    setContentView(scroll);
    label("H E X   /   M O B I L E", 13, 0xffa7bfff);
    label("Speak.\nIt appears.", 36, Color.WHITE).setTypeface(null, Typeface.BOLD);
    label(
        "Tap a text field. Tap Hex. Speak.\nYour words appear where you were typing.",
        16,
        0xffb3adb9);
    status = label("", 14, 0xffa7bfff);
    retryBanner = new LinearLayout(this);
    retryBanner.setOrientation(LinearLayout.VERTICAL);
    retryBanner.setPadding(dp(16), dp(12), dp(16), dp(12));
    GradientDrawable retryBg = new GradientDrawable();
    retryBg.setColor(0xff2a2318);
    retryBg.setStroke(dp(1), 0xff8c6d36);
    retryBg.setCornerRadius(dp(14));
    retryBanner.setBackground(retryBg);
    retryErrorLabel = new TextView(this);
    retryErrorLabel.setTextColor(0xfff5c26b);
    retryErrorLabel.setTextSize(14);
    retryBanner.addView(retryErrorLabel);
    retryAiButton = new Button(this);
    retryAiButton.setText("Retry AI cleanup on last transcript");
    retryAiButton.setAllCaps(false);
    retryAiButton.setTextColor(Color.WHITE);
    GradientDrawable retryBtnBg = new GradientDrawable();
    retryBtnBg.setColor(0xff42341c);
    retryBtnBg.setStroke(dp(1), 0xffb38b47);
    retryBtnBg.setCornerRadius(dp(12));
    retryAiButton.setBackground(retryBtnBg);
    LinearLayout.LayoutParams retryBtnParams = new LinearLayout.LayoutParams(-1, dp(48));
    retryBtnParams.topMargin = dp(10);
    retryBanner.addView(retryAiButton, retryBtnParams);
    retryAiButton.setOnClickListener(v -> retryLastTranscriptAiCleanup());
    LinearLayout.LayoutParams bannerParams = new LinearLayout.LayoutParams(-1, -2);
    bannerParams.bottomMargin = dp(8);
    retryBanner.setVisibility(View.GONE);
    column.addView(retryBanner, bannerParams);
    button(
        "1   Allow microphone",
        () ->
            requestPermissions(
                Build.VERSION.SDK_INT >= 33
                    ? new String[] {
                      Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS
                    }
                    : new String[] {Manifest.permission.RECORD_AUDIO},
                1));
    button(
        "2   Enable the floating bubble",
        () ->
            new AlertDialog.Builder(this)
                .setTitle("Let Hex insert your words")
                .setMessage(
                    getString(R.string.accessibility_description)
                        + "\n\n"
                        + "On the next screen, select Hex Mobile and enable it. You can turn it off"
                        + " there at any time.")
                .setPositiveButton(
                    "Open accessibility settings",
                    (d, w) -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)))
                .setNegativeButton("Cancel", null)
                .show());
    button("Transcription models", () -> startActivity(new Intent(this, ModelsActivity.class)));
    button("Transcript cleanup", () -> startActivity(new Intent(this, CleanupActivity.class)));
    button("Bubble appearance", () -> startActivity(new Intent(this, AppearanceActivity.class)));
    button("Transcript history", () -> startActivity(new Intent(this, HistoryActivity.class)));
    button("NewEra customizations", () -> startActivity(new Intent(this, CustomizationsActivity.class)));
    label("SCREEN", 12, 0xffb3adb9);
    Switch keepScreenOn = new Switch(this);
    keepScreenOn.setText("Keep screen on while using Hex");
    keepScreenOn.setTextColor(Color.WHITE);
    keepScreenOn.setChecked(Prefs.keepScreenOn(this));
    column.addView(keepScreenOn);
    keepScreenOn.setOnCheckedChangeListener(
        (b, enabled) -> Prefs.get(this).edit().putBoolean("keepScreenOn", enabled).apply());
    label(
        "Keeps the screen awake in Hex and while the bubble records or transcribes. Your normal"
            + " screen timeout resumes when dictation ends. You can still lock the phone with the"
            + " power button.",
        14,
        0xffb3adb9);
    label("FINE-TUNING LOGS (OPTIONAL)", 12, 0xffb3adb9);
    Switch trainingLogs = new Switch(this);
    trainingLogs.setText("Log transcripts & edits for fine-tuning");
    trainingLogs.setTextColor(Color.WHITE);
    trainingLogs.setChecked(Prefs.trainingLogEnabled(this));
    column.addView(trainingLogs);
    trainingLogs.setOnCheckedChangeListener(
        (b, enabled) -> {
          Prefs.get(this).edit().putBoolean("trainingLogEnabled", enabled).apply();
          if (enabled) TrainingLogger.flushInBackground(this, true);
        });
    label(
        "Off by default. When enabled, sends post-dictation corrections and offline transcripts to"
            + " your private Godseye server (requires --corpus-log on the server) so future"
            + " cleanup fine-tunes learn from your edits. Password fields are never logged.",
        14,
        0xffb3adb9);
    label("TRANSCRIPTION", 12, 0xffb3adb9);
    local = new Switch(this);
    local.setText("On this phone · offline");
    local.setTextColor(Color.WHITE);
    local.setChecked(Prefs.local(this));
    column.addView(local);
    boolean available = SpeechRecognizer.isOnDeviceRecognitionAvailable(this);
    label(
        available
            ? "Android reports an on-device recognizer. A downloaded language may still be needed."
            : "No on-device recognizer detected here. Use Godseye below. There is no automatic"
                + " cloud fallback.",
        14,
        0xffb3adb9);
    local.setOnCheckedChangeListener(
        (b, v) -> Prefs.get(this).edit().putBoolean("local", v).apply());
    endpoint =
        field(
            "Godseye URL · https://…",
            Prefs.endpoint(this),
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
    token =
        field(
            "Server access token",
            Prefs.token(this),
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
    button(
        "Save server settings",
        () -> {
          try {
            String url = endpoint.getText().toString().trim().replaceAll("/+$", "");
            URI uri = URI.create(url);
            boolean loopback =
                "127.0.0.1".equals(uri.getHost())
                    || "10.0.2.2".equals(uri.getHost())
                    || "localhost".equals(uri.getHost());
            if ((!"https".equals(uri.getScheme()) && !("http".equals(uri.getScheme()) && loopback))
                || uri.getHost() == null
                || uri.getUserInfo() != null
                || uri.getQuery() != null
                || uri.getFragment() != null) throw new IllegalArgumentException();
            Prefs.get(this)
                .edit()
                .putString("endpoint", url)
                .putString("token", token.getText().toString().trim())
                .apply();
            toast("Server saved");
            Customizations.syncInBackground(this);
          } catch (Exception e) {
            toast("Enter an HTTPS URL, or a loopback URL for emulator testing.");
          }
        });
    label(
        "Godseye mode sends only your recording to your server. Keep Godseye awake and connected."
            + " No subscription or paid API is required.",
        14,
        0xffb3adb9);
    button(
        "Test server connection",
        () ->
            new Thread(
                    () -> {
                      try {
                        String result = RemoteTranscriber.health(this);
                        runOnUiThread(() -> toast(result));
                      } catch (Exception e) {
                        runOnUiThread(
                            () -> toast("Cannot reach server. Check URL, token and connection."));
                      }
                    })
                .start());
    button(
        "Recover last transcript",
        () -> showRecoveryDialog());
    label(
        "EARLY ANDROID BUILD\n"
            + "An independent companion inspired by Hex. Password fields are excluded. Some apps do"
            + " not expose editable fields to Android accessibility.",
        12,
        0xff89818f);
  }

  @Override
  public void onResume() {
    super.onResume();
    Customizations.syncInBackground(this);
    TrainingLogger.flushInBackground(this);
    if (local != null) local.setChecked(Prefs.local(this));
    if (status != null)
      status.setText(
          (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                      == PackageManager.PERMISSION_GRANTED
                  ? "Mic ready"
                  : "Mic permission needed")
              + "  ·  "
              + (BubbleService.instance != null ? "Bubble enabled" : "Bubble disabled"));
    refreshRetryBanner();
  }

  private void refreshRetryBanner() {
    if (retryBanner == null) return;
    boolean show =
        lastCleanupError != null
            && !lastCleanupError.isBlank()
            && lastRawTranscript != null
            && !lastRawTranscript.isBlank()
            && !Prefs.endpoint(this).isBlank();
    retryBanner.setVisibility(show ? View.VISIBLE : View.GONE);
    if (show) {
      retryErrorLabel.setText("Last AI cleanup fell back: " + lastCleanupError);
      retryAiButton.setEnabled(true);
      retryAiButton.setText("Retry AI cleanup on last transcript");
    }
  }

  private void showRecoveryDialog() {
    String text = recoveryTranscript();
    if (text == null) {
      toast("No transcript to recover");
      return;
    }
    StringBuilder msg = new StringBuilder();
    if (lastCleanupError != null && !lastCleanupError.isBlank()) {
      msg.append("AI cleanup note: ").append(lastCleanupError).append("\n\n");
    }
    msg.append(text);
    AlertDialog.Builder builder =
        new AlertDialog.Builder(this)
            .setTitle("Your transcript")
            .setMessage(msg.toString())
            .setPositiveButton(
                "Copy",
                (d, w) -> {
                  copyTranscript(this, text);
                  clearRecovery();
                })
            .setNegativeButton("Discard", (d, w) -> clearRecovery());
    if (lastRawTranscript != null
        && !lastRawTranscript.isBlank()
        && !Prefs.endpoint(this).isBlank()) {
      builder.setNeutralButton("Retry AI", (d, w) -> retryLastTranscriptAiCleanup());
    }
    builder.show();
  }

  private void retryLastTranscriptAiCleanup() {
    String raw = lastRawTranscript;
    String prev = recoveryTranscript();
    long historyId = lastHistoryId;
    String prevMode = lastMode;
    if (raw == null || raw.isBlank()) {
      toast("No raw transcript available to retry.");
      return;
    }
    if (retryAiButton != null) {
      retryAiButton.setEnabled(false);
      retryAiButton.setText("Retrying AI cleanup…");
    }
    new Thread(
            () -> {
              DictationService.AiRetryOutcome outcome =
                  DictationService.retryAiCleanup(
                      this, historyId, raw, prev == null ? "" : prev, prevMode);
              runOnUiThread(
                  () -> {
                    if (isFinishing() || isDestroyed()) return;
                    refreshRetryBanner();
                    toast(outcome.message());
                    if (outcome.success()) {
                      showRecoveryDialog();
                    }
                  });
            },
            "hex-main-ai-retry")
        .start();
  }

  TextView label(String text, int size, int color) {
    TextView v = new TextView(this);
    v.setText(text);
    v.setTextSize(size);
    v.setTextColor(color);
    v.setPadding(0, dp(12), 0, dp(12));
    column.addView(v);
    return v;
  }

  EditText field(String hint, String text, int type) {
    EditText e = new EditText(this);
    e.setHint(hint);
    e.setText(text);
    e.setTextSize(16);
    e.setTextColor(Color.WHITE);
    e.setHintTextColor(0xff89818f);
    e.setInputType(type);
    e.setSingleLine(true);
    if ((type & InputType.TYPE_TEXT_VARIATION_PASSWORD) != 0) {
      e.setTransformationMethod(android.text.method.PasswordTransformationMethod.getInstance());
    }
    column.addView(e);
    return e;
  }

  void button(String text, Runnable action) {
    Button b = new Button(this);
    b.setText(text);
    b.setAllCaps(false);
    b.setTextColor(Color.WHITE);
    GradientDrawable bg = new GradientDrawable();
    bg.setColor(0xff303030);
    bg.setStroke(dp(1), 0xff484848);
    bg.setCornerRadius(dp(16));
    b.setBackground(bg);
    LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, dp(54));
    p.topMargin = dp(12);
    p.bottomMargin = dp(4);
    column.addView(b, p);
    b.setOnClickListener(v -> action.run());
  }

  void toast(String text) {
    Toast.makeText(this, text, Toast.LENGTH_LONG).show();
  }
}
