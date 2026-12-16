package dev.nosa.hex;

import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.method.PasswordTransformationMethod;
import android.view.View;
import android.widget.*;
import java.util.ArrayList;
import java.util.List;
import org.json.*;

public class CleanupActivity extends SettingsScreen {
  private static final String SAMPLE_DICTATION =
      "Um, hey, can we, like, meet on Tuesday? Actually no, make that Wednesday at three thirty pm,"
          + " uh, to go over the the project.";

  private final Handler handler = new Handler(Looper.getMainLooper());
  private Switch enabledSwitch, aiSwitch, contextSwitch;
  private Button styleButton, promptButton, providerButton, saveButton, clearKeyButton, testButton;
  private TextView serverStatus;
  private LinearLayout catalogRows;
  private EditText urlField, modelField, apiKeyField, notesField;

  private String selectedProvider = "rules";
  private String savedSystemPrompt = "";
  private String defaultSystemPrompt = "";
  private boolean hasSavedApiKey;
  private boolean visible;
  private boolean polling;
  private String renderedCatalog = "";
  private List<String> detectedOllamaModels = new ArrayList<>();
  private final Runnable pollCatalog = () -> loadServerConfig(true);

  @Override
  public void onCreate(Bundle state) {
    super.onCreate(state);
    label("P O S T - P R O C E S S I N G", 12, 0xffa7bfff);
    label("What you meant to say.", 30, 0xfff6f4f0);
    label(
        "Cleans up misheard words, fillers, stutters, false starts, self-corrections, punctuation,"
            + " and formatting right after speech is transcribed.",
        15,
        0xffb3adb9);

    enabledSwitch = new Switch(this);
    enabledSwitch.setText("Clean up transcripts");
    enabledSwitch.setTextColor(0xfff6f4f0);
    enabledSwitch.setChecked(Prefs.postprocessEnabled(this));
    column.addView(enabledSwitch);

    aiSwitch = new Switch(this);
    aiSwitch.setText("Use AI cleanup on server");
    aiSwitch.setTextColor(0xfff6f4f0);
    aiSwitch.setChecked(Prefs.postprocessAi(this));
    column.addView(aiSwitch);

    contextSwitch = new Switch(this);
    contextSwitch.setText("Match surrounding sentence");
    contextSwitch.setTextColor(0xfff6f4f0);
    contextSwitch.setChecked(Prefs.contextAware(this));
    column.addView(contextSwitch);

    styleButton = button("", this::chooseStyle);
    promptButton = button("System prompt: Default (word-preserving)", this::editSystemPrompt);
    testButton = button("Test cleanup with sample dictation", this::runTest);

    enabledSwitch.setOnCheckedChangeListener(
        (v, value) -> {
          Prefs.get(this).edit().putBoolean("postprocessEnabled", value).apply();
          refreshLocalControls();
        });
    aiSwitch.setOnCheckedChangeListener(
        (v, value) -> {
          Prefs.get(this).edit().putBoolean("postprocessAi", value).apply();
          refreshLocalControls();
        });
    contextSwitch.setOnCheckedChangeListener(
        (v, value) -> Prefs.get(this).edit().putBoolean("postprocessContext", value).apply());

    label("LOCAL CLEANUP MODELS (OLLAMA ON SERVER)", 12, 0xffb3adb9);
    serverStatus = label("Checking server…", 14, 0xffa7bfff);
    catalogRows = new LinearLayout(this);
    catalogRows.setOrientation(LinearLayout.VERTICAL);
    column.addView(catalogRows);

    label("ADVANCED / CLOUD API ENGINE", 12, 0xffb3adb9);
    providerButton = button("Provider: Built-in rules only", this::chooseProvider);

    urlField =
        field(
            "Endpoint URL (e.g. http://127.0.0.1:11434)",
            "",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI,
            true);
    modelField =
        field(
            "Model name (e.g. qwen2.5:3b or gpt-4.1-nano)",
            "",
            InputType.TYPE_CLASS_TEXT,
            true);
    apiKeyField =
        field(
            "API key (optional for local models)",
            "",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD,
            true);
    notesField =
        field(
            "Custom cleanup notes (optional)",
            "",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            false);

    saveButton = button("Save server AI settings", () -> saveServerConfig(false));
    clearKeyButton = button("Clear saved API key", () -> saveServerConfig(true));
    clearKeyButton.setVisibility(View.GONE);

    label(
        "Synced NewEra vocabulary terms are shared with the cleanup model to fix misheard names and"
            + " technical words. When Match surrounding sentence is on, up to 120 characters before"
            + " and after your cursor are used so mid-sentence additions match capitalization,"
            + " punctuation, and spacing. Password fields are never read. Offline phone recognition"
            + " stays local. If AI cleanup is unavailable or times out, Hex falls back to basic"
            + " cleanup so your words are never lost.",
        13,
        0xff89818f);

    refreshLocalControls();
    refreshProviderFields();
  }

  @Override
  public void onResume() {
    super.onResume();
    visible = true;
    loadServerConfig(false);
  }

  @Override
  public void onPause() {
    visible = false;
    handler.removeCallbacks(pollCatalog);
    super.onPause();
  }

  private EditText field(String hint, String value, int inputType, boolean singleLine) {
    EditText e = new EditText(this);
    e.setHint(hint);
    e.setText(value);
    e.setTextSize(15);
    e.setTextColor(Color.WHITE);
    e.setHintTextColor(0xff89818f);
    e.setInputType(inputType);
    e.setSingleLine(singleLine);
    if (!singleLine) {
      e.setMinLines(2);
      e.setMaxLines(4);
    }
    if ((inputType & InputType.TYPE_TEXT_VARIATION_PASSWORD) != 0) {
      e.setTransformationMethod(PasswordTransformationMethod.getInstance());
    }
    column.addView(e);
    return e;
  }

  private void refreshLocalControls() {
    boolean enabled = Prefs.postprocessEnabled(this);
    aiSwitch.setEnabled(enabled);
    styleButton.setEnabled(enabled && Prefs.postprocessAi(this));
    String style = Prefs.postprocessStyle(this);
    String styleLabel =
        switch (style) {
          case "light" -> "Light (fillers & punctuation)";
          case "polished" -> "Polished (crisp prose)";
          default -> "Natural (Wispr-style)";
        };
    styleButton.setText("Cleanup style: " + styleLabel);
  }

  private void refreshProviderFields() {
    String label =
        switch (selectedProvider) {
          case "bundled" -> "Bundled in Hex server (no Ollama)";
          case "ollama" -> "Ollama (local on Godseye)";
          case "openai" -> "OpenAI-compatible API / llama-server";
          case "anthropic" -> "Anthropic API";
          default -> "Built-in rules only (no AI)";
        };
    providerButton.setText("Provider: " + label);
    boolean usesLlm = !"rules".equals(selectedProvider);
    boolean isBundled = "bundled".equals(selectedProvider);
    int visibility = usesLlm ? View.VISIBLE : View.GONE;
    urlField.setVisibility(usesLlm && !isBundled ? View.VISIBLE : View.GONE);
    modelField.setVisibility(visibility);
    apiKeyField.setVisibility(
        usesLlm && !isBundled && !"ollama".equals(selectedProvider) ? View.VISIBLE : View.GONE);
    notesField.setVisibility(visibility);
    apiKeyField.setHint(
        hasSavedApiKey
            ? "API key saved on server (leave blank to keep)"
            : "API key (optional for local models)");
    clearKeyButton.setVisibility(
        usesLlm && hasSavedApiKey && !isBundled && !"ollama".equals(selectedProvider)
            ? View.VISIBLE
            : View.GONE);
  }

  private void chooseStyle() {
    String[] keys = {"light", "natural", "polished"};
    String[] labels = {
      "Light — fillers, stutters & punctuation",
      "Natural — Wispr-style cleanup, keeps your voice",
      "Polished — crisp, well-structured prose"
    };
    String current = Prefs.postprocessStyle(this);
    int selected = 1;
    for (int i = 0; i < keys.length; i++) {
      if (keys[i].equals(current)) selected = i;
    }
    new AlertDialog.Builder(this)
        .setTitle("Cleanup style")
        .setSingleChoiceItems(
            labels,
            selected,
            (dialog, which) -> {
              Prefs.get(this).edit().putString("postprocessStyle", keys[which]).apply();
              dialog.dismiss();
              refreshLocalControls();
            })
        .setNegativeButton("Cancel", null)
        .show();
  }

  private void chooseProvider() {
    String[] labels = {
      "Bundled in Hex server (no Ollama, recommended)",
      "Ollama (local on Godseye)",
      "llama-server (local GGUF on Godseye)",
      "LM Studio (local on Godseye)",
      "Groq API (ultra-fast cloud)",
      "OpenAI API",
      "OpenRouter API (hosts Inkling 2 Mini & more)",
      "Google Gemini (OpenAI-compatible)",
      "Anthropic API",
      "Built-in rules only (no AI)"
    };
    new AlertDialog.Builder(this)
        .setTitle("Choose cleanup engine")
        .setItems(
            labels,
            (dialog, which) -> {
              switch (which) {
                case 0 -> applyPreset("bundled", "", "hex-cleanup-qwen");
                case 1 -> applyPreset("ollama", "http://127.0.0.1:11434",
                    detectedOllamaModels.isEmpty() ? "hex-cleanup-qwen:latest" : detectedOllamaModels.get(0));
                case 2 -> applyPreset("openai", "http://127.0.0.1:8080/v1", "local-model");
                case 3 -> applyPreset("openai", "http://127.0.0.1:1234/v1", "local-model");
                case 4 -> applyPreset("openai", "https://api.groq.com/openai/v1", "llama-3.3-70b-versatile");
                case 5 -> applyPreset("openai", "https://api.openai.com/v1", "gpt-4.1-nano");
                case 6 -> applyPreset("openai", "https://openrouter.ai/api/v1", "openai/gpt-4.1-nano");
                case 7 -> applyPreset(
                    "openai",
                    "https://generativelanguage.googleapis.com/v1beta/openai",
                    "gemini-2.5-flash-lite");
                case 8 -> applyPreset("anthropic", "https://api.anthropic.com", "claude-haiku-4-5");
                default -> applyPreset("rules", "", "");
              }
            })
        .setNegativeButton("Cancel", null)
        .show();
  }

  private void applyPreset(String provider, String url, String suggestedModel) {
    selectedProvider = provider;
    urlField.setText(url);
    if (!suggestedModel.isEmpty()) modelField.setText(suggestedModel);
    refreshProviderFields();
  }

  private void loadServerConfig(boolean catalogOnly) {
    if (Prefs.endpoint(this).isBlank()) {
      serverStatus.setText(
          "No Godseye server configured yet. Basic offline cleanup works on your phone; configure"
              + " Godseye on the main screen to enable AI cleanup.");
      saveButton.setEnabled(false);
      return;
    }
    if (polling) return;
    polling = true;
    if (!catalogOnly) {
      serverStatus.setText("Loading server cleanup settings…");
      saveButton.setEnabled(false);
    }
    new Thread(
            () -> {
              try {
                JSONObject cfg = RemoteTranscriber.postprocessConfig(this);
                runOnUiThread(
                    () -> {
                      polling = false;
                      if (!visible || isFinishing() || isDestroyed()) return;
                      applyServerConfig(cfg, true, !catalogOnly);
                      saveButton.setEnabled(true);
                    });
              } catch (Exception e) {
                runOnUiThread(
                    () -> {
                      polling = false;
                      if (!visible || isFinishing() || isDestroyed()) return;
                      if (!catalogOnly) {
                        serverStatus.setText(
                            "Could not reach Godseye's /postprocess endpoint. Update and restart"
                                + " hex_server.py on Godseye, and check Tailscale.");
                      }
                      saveButton.setEnabled(true);
                    });
              }
            },
            "hex-postprocess-load")
        .start();
  }

  private void applyServerConfig(JSONObject cfg, boolean updateCatalog, boolean overwriteFields) {
    selectedProvider = cfg.optString("provider", "rules");
    hasSavedApiKey = cfg.optBoolean("has_api_key", false);
    savedSystemPrompt = cfg.optString("system_prompt", "");
    defaultSystemPrompt = cfg.optString("default_system_prompt", defaultSystemPrompt);
    if (promptButton != null) {
      promptButton.setText(
          savedSystemPrompt.isBlank()
              ? "System prompt: Default (word-preserving)"
              : "System prompt: Custom (tap to edit)");
    }
    if (overwriteFields) {
      urlField.setText(cfg.optString("base_url", ""));
      modelField.setText(cfg.optString("model", ""));
      apiKeyField.setText("");
      notesField.setText(cfg.optString("custom_instructions", ""));
    }
    if (updateCatalog) {
      detectedOllamaModels = new ArrayList<>();
      JSONArray detected = cfg.optJSONArray("detected_ollama_models");
      if (detected != null) {
        for (int i = 0; i < detected.length(); i++) {
          String name = detected.optString(i, "");
          if (!name.isEmpty()) detectedOllamaModels.add(name);
        }
      }
      renderCatalog(cfg.optJSONArray("catalog"));
    }
    boolean ready = cfg.optBoolean("ai_configured", false);
    String summary;
    if (ready) {
      summary = "Connected · Active AI: " + selectedProvider + " (" + cfg.optString("model", "") + ")";
    } else if (!detectedOllamaModels.isEmpty()) {
      summary =
          "Connected · Local Ollama detected ("
              + detectedOllamaModels.size()
              + " installed). Tap Use on any model below.";
    } else {
      summary =
          "Connected · Using built-in rules only. Download a local Ollama model below or pick a"
              + " cloud API.";
    }
    serverStatus.setText(summary);
    refreshProviderFields();
  }

  private void renderCatalog(JSONArray catalog) {
    if (catalog == null) return;
    String key = catalog.toString();
    boolean anyDownloading = false;
    for (int i = 0; i < catalog.length(); i++) {
      JSONObject m = catalog.optJSONObject(i);
      if (m != null && !m.isNull("download") && m.optString("download", "").startsWith("Downloading")) {
        anyDownloading = true;
        break;
      }
    }
    if (anyDownloading && visible) {
      handler.removeCallbacks(pollCatalog);
      handler.postDelayed(pollCatalog, 2500);
    }
    if (key.equals(renderedCatalog)) return;
    renderedCatalog = key;
    catalogRows.removeAllViews();
    for (int i = 0; i < catalog.length(); i++) {
      JSONObject m = catalog.optJSONObject(i);
      if (m == null) continue;
      String id = m.optString("id");
      boolean installed = m.optBoolean("installed");
      boolean active = m.optBoolean("active");
      String progress = m.isNull("download") ? "" : m.optString("download");

      LinearLayout card = new LinearLayout(this);
      card.setOrientation(LinearLayout.VERTICAL);
      card.setPadding(dp(16), dp(12), dp(16), dp(12));
      GradientDrawable bg = new GradientDrawable();
      bg.setColor(active ? 0xff2c2c2c : 0xff171717);
      bg.setCornerRadius(dp(14));
      bg.setStroke(dp(1), active ? 0xffa7bfff : 0xff303030);
      card.setBackground(bg);
      LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
      lp.bottomMargin = dp(10);
      catalogRows.addView(card, lp);

      TextView title = new TextView(this);
      title.setText(m.optString("name", id));
      title.setTextSize(17);
      title.setTextColor(Color.WHITE);
      title.setTypeface(null, Typeface.BOLD);
      card.addView(title);

      TextView detail = new TextView(this);
      detail.setText(m.optString("detail", ""));
      detail.setTextSize(13);
      detail.setTextColor(0xffaaaaaa);
      detail.setPadding(0, dp(4), 0, dp(4));
      card.addView(detail);

      TextView meta = new TextView(this);
      meta.setText(
          m.optString("size", "")
              + "  ·  "
              + (installed ? "Installed" : progress.isBlank() ? "Not downloaded" : progress));
      meta.setTextSize(13);
      meta.setTextColor(0xffbbbbbb);
      meta.setPadding(0, 0, 0, dp(8));
      card.addView(meta);

      Button action = new Button(this);
      action.setAllCaps(false);
      action.setText(active ? "●  Active" : installed ? "Use" : "Download");
      action.setEnabled(!active && !progress.startsWith("Downloading"));
      card.addView(action);
      action.setOnClickListener(
          v -> {
            if (installed) {
              selectLocalOllamaModel(id);
            } else {
              action.setEnabled(false);
              action.setText("Starting download…");
              new Thread(
                      () -> {
                        try {
                          RemoteTranscriber.pullPostprocessModel(this, id);
                        } catch (Exception e) {
                          runOnUiThread(
                              () -> toast("Could not start download. Check Ollama on Godseye."));
                        }
                        runOnUiThread(
                            () -> {
                              handler.removeCallbacks(pollCatalog);
                              loadServerConfig(true);
                            });
                      },
                      "hex-pp-pull")
                  .start();
            }
          });
    }
  }

  private void editSystemPrompt() {
    if (Prefs.endpoint(this).isBlank()) {
      toast("Configure your Godseye server on the main screen first.");
      return;
    }
    EditText editor = new EditText(this);
    editor.setText(savedSystemPrompt.isBlank() ? defaultSystemPrompt : savedSystemPrompt);
    editor.setHint("System prompt for AI cleanup…");
    editor.setInputType(
        InputType.TYPE_CLASS_TEXT
            | InputType.TYPE_TEXT_FLAG_MULTI_LINE
            | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
    editor.setMinLines(6);
    editor.setMaxLines(14);
    editor.setTextSize(14);
    editor.setPadding(dp(16), dp(12), dp(16), dp(12));
    ScrollView scroll = new ScrollView(this);
    scroll.addView(editor);
    new AlertDialog.Builder(this)
        .setTitle("Cleanup system prompt")
        .setView(scroll)
        .setPositiveButton(
            "Save",
            (d, w) -> saveSystemPrompt(editor.getText().toString().trim()))
        .setNeutralButton(
            "Reset default",
            (d, w) -> saveSystemPrompt(""))
        .setNegativeButton("Cancel", null)
        .show();
  }

  private void saveSystemPrompt(String promptText) {
    String effective = promptText.equals(defaultSystemPrompt.trim()) ? "" : promptText;
    serverStatus.setText("Saving system prompt to Godseye…");
    new Thread(
            () -> {
              try {
                JSONObject payload = new JSONObject();
                payload.put("system_prompt", effective);
                RemoteTranscriber.updatePostprocessConfig(this, payload);
                JSONObject refreshed = RemoteTranscriber.postprocessConfig(this);
                runOnUiThread(
                    () -> {
                      if (!visible || isFinishing() || isDestroyed()) return;
                      applyServerConfig(refreshed, true, false);
                      toast(
                          effective.isEmpty()
                              ? "Reset to default word-preserving prompt"
                              : "Custom system prompt saved");
                    });
              } catch (Exception e) {
                runOnUiThread(
                    () -> {
                      if (!visible || isFinishing() || isDestroyed()) return;
                      toast("Could not save system prompt. Check Godseye connection.");
                    });
              }
            },
            "hex-pp-prompt")
        .start();
  }

  private void selectLocalOllamaModel(String modelId) {
    String ollamaUrl =
        "ollama".equals(selectedProvider) && !urlField.getText().toString().isBlank()
            ? urlField.getText().toString().trim()
            : "http://127.0.0.1:11434";
    serverStatus.setText("Switching cleanup model to " + modelId + "…");
    new Thread(
            () -> {
              try {
                JSONObject payload = new JSONObject();
                payload.put("provider", "ollama");
                payload.put("base_url", ollamaUrl);
                payload.put("model", modelId);
                payload.put("style", Prefs.postprocessStyle(this));
                payload.put("custom_instructions", notesField.getText().toString().trim());
                RemoteTranscriber.updatePostprocessConfig(this, payload);
                RemoteTranscriber.prepareInBackground(this);
                JSONObject refreshed = RemoteTranscriber.postprocessConfig(this);
                runOnUiThread(
                    () -> {
                      if (!visible || isFinishing() || isDestroyed()) return;
                      applyServerConfig(refreshed, true, true);
                      toast("Cleanup model set to " + modelId);
                    });
              } catch (Exception e) {
                runOnUiThread(
                    () -> {
                      if (!visible || isFinishing() || isDestroyed()) return;
                      toast("Could not switch cleanup model. Check Godseye connection.");
                    });
              }
            },
            "hex-pp-select")
        .start();
  }

  private void saveServerConfig(boolean clearApiKey) {
    if (Prefs.endpoint(this).isBlank()) {
      toast("Configure your Godseye server on the main screen first.");
      return;
    }
    String url = urlField.getText().toString().trim();
    String model = modelField.getText().toString().trim();
    String key = apiKeyField.getText().toString().trim();
    String notes = notesField.getText().toString().trim();
    if (!"rules".equals(selectedProvider) && model.isEmpty()) {
      toast("Enter a model name first.");
      return;
    }
    saveButton.setEnabled(false);
    clearKeyButton.setEnabled(false);
    serverStatus.setText("Saving to Godseye…");
    new Thread(
            () -> {
              try {
                JSONObject payload = new JSONObject();
                payload.put("provider", selectedProvider);
                payload.put("base_url", url);
                payload.put("model", model);
                payload.put("style", Prefs.postprocessStyle(this));
                payload.put("custom_instructions", notes);
                if (clearApiKey) {
                  payload.put("clear_api_key", true);
                } else if (!key.isEmpty()) {
                  payload.put("api_key", key);
                }
                RemoteTranscriber.updatePostprocessConfig(this, payload);
                JSONObject refreshed = RemoteTranscriber.postprocessConfig(this);
                runOnUiThread(
                    () -> {
                      if (!visible || isFinishing() || isDestroyed()) return;
                      applyServerConfig(refreshed, true, true);
                      saveButton.setEnabled(true);
                      clearKeyButton.setEnabled(true);
                      toast(clearApiKey ? "Saved API key cleared" : "Server AI settings saved");
                    });
              } catch (Exception e) {
                runOnUiThread(
                    () -> {
                      if (!visible || isFinishing() || isDestroyed()) return;
                      serverStatus.setText(
                          "Could not save settings. Use HTTPS for remote APIs (or localhost HTTP),"
                              + " and check your server connection.");
                      saveButton.setEnabled(true);
                      clearKeyButton.setEnabled(true);
                    });
              }
            },
            "hex-postprocess-save")
        .start();
  }

  private void runTest() {
    testButton.setEnabled(false);
    boolean useServer =
        Prefs.postprocessEnabled(this)
            && Prefs.postprocessAi(this)
            && !Prefs.endpoint(this).isBlank();
    if (!useServer) {
      String cleaned =
          Prefs.postprocessEnabled(this) ? TranscriptCleaner.clean(SAMPLE_DICTATION) : SAMPLE_DICTATION;
      testButton.setEnabled(true);
      showTestResult(
          cleaned,
          Prefs.postprocessEnabled(this) ? "On-phone rules (offline)" : "Cleanup disabled",
          0,
          null);
      return;
    }
    serverStatus.setText("Testing cleanup on Godseye…");
    new Thread(
            () -> {
              try {
                JSONObject result =
                    RemoteTranscriber.postprocess(this, SAMPLE_DICTATION, Prefs.postprocessStyle(this));
                String text = result.optString("text", SAMPLE_DICTATION);
                String backend = result.optString("backend", "rules");
                long ms = result.optLong("postprocess_ms", 0);
                String error = result.isNull("error") ? null : result.optString("error", null);
                runOnUiThread(
                    () -> {
                      if (!visible || isFinishing() || isDestroyed()) return;
                      testButton.setEnabled(true);
                      loadServerConfig(true);
                      showTestResult(text, backend, ms, error);
                    });
              } catch (Exception e) {
                runOnUiThread(
                    () -> {
                      if (!visible || isFinishing() || isDestroyed()) return;
                      testButton.setEnabled(true);
                      String fallback = TranscriptCleaner.clean(SAMPLE_DICTATION);
                      showTestResult(
                          fallback,
                          "On-phone fallback",
                          0,
                          "Could not reach Godseye /postprocess");
                    });
              }
            },
            "hex-postprocess-test")
        .start();
  }

  private void showTestResult(String cleaned, String backend, long ms, String error) {
    StringBuilder message = new StringBuilder();
    message.append("Raw speech:\n").append(SAMPLE_DICTATION).append("\n\n");
    message.append("Cleaned output:\n").append(cleaned).append("\n\n");
    message.append("Engine: ").append(backend);
    if (ms > 0) message.append(" · ").append(ms).append(" ms");
    if (error != null && !error.isBlank()) {
      message.append("\nFallback reason: ").append(error);
    }
    new AlertDialog.Builder(this)
        .setTitle("Cleanup preview")
        .setMessage(message.toString())
        .setPositiveButton("Done", null)
        .show();
  }

  private void toast(String message) {
    Toast.makeText(this, message, Toast.LENGTH_LONG).show();
  }
}
