package dev.nosa.hex;

import android.app.AlertDialog;
import android.graphics.Color;
import android.os.Bundle;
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

  private Switch enabledSwitch, aiSwitch;
  private Button styleButton, providerButton, ollamaModelsButton, saveButton, clearKeyButton, testButton;
  private TextView serverStatus;
  private EditText urlField, modelField, apiKeyField, notesField;

  private String selectedProvider = "rules";
  private boolean hasSavedApiKey;
  private List<String> detectedOllamaModels = new ArrayList<>();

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

    styleButton = button("", this::chooseStyle);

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

    label("SERVER AI ENGINE", 12, 0xffb3adb9);
    serverStatus = label("Checking server…", 14, 0xffa7bfff);
    providerButton = button("Provider: Built-in rules only", this::chooseProvider);
    ollamaModelsButton = button("Pick local Ollama model", this::chooseOllamaModel);
    ollamaModelsButton.setVisibility(View.GONE);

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
    testButton = button("Test cleanup with sample dictation", this::runTest);

    label(
        "Synced NewEra vocabulary terms are shared with the cleanup model to fix misheard names and"
            + " technical words. Field contents are never sent. Offline phone recognition always"
            + " uses local rule-based cleanup so your words stay on the phone. If AI cleanup is"
            + " unavailable or times out, Hex falls back to basic cleanup so your words are never"
            + " lost.",
        13,
        0xff89818f);

    refreshLocalControls();
    refreshProviderFields();
    loadServerConfig();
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
          case "ollama" -> "Ollama (local on Godseye)";
          case "openai" -> "OpenAI-compatible API / llama-server";
          case "anthropic" -> "Anthropic API";
          default -> "Built-in rules only (no AI)";
        };
    providerButton.setText("Provider: " + label);
    boolean usesLlm = !"rules".equals(selectedProvider);
    int visibility = usesLlm ? View.VISIBLE : View.GONE;
    urlField.setVisibility(visibility);
    modelField.setVisibility(visibility);
    apiKeyField.setVisibility(usesLlm && !"ollama".equals(selectedProvider) ? View.VISIBLE : View.GONE);
    notesField.setVisibility(visibility);
    apiKeyField.setHint(
        hasSavedApiKey
            ? "API key saved on server (leave blank to keep)"
            : "API key (optional for local models)");
    clearKeyButton.setVisibility(
        usesLlm && hasSavedApiKey && !"ollama".equals(selectedProvider) ? View.VISIBLE : View.GONE);
    if ("ollama".equals(selectedProvider) && !detectedOllamaModels.isEmpty()) {
      ollamaModelsButton.setVisibility(View.VISIBLE);
      ollamaModelsButton.setText(
          "Pick local Ollama model (" + detectedOllamaModels.size() + " installed)");
    } else {
      ollamaModelsButton.setVisibility(View.GONE);
    }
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
      "Ollama (local on Godseye)",
      "llama-server (local GGUF on Godseye)",
      "LM Studio (local on Godseye)",
      "Groq API (fast cloud)",
      "OpenAI API",
      "OpenRouter API",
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
                case 0 -> applyPreset("ollama", "http://127.0.0.1:11434",
                    detectedOllamaModels.isEmpty() ? "qwen2.5:3b" : detectedOllamaModels.get(0));
                case 1 -> applyPreset("openai", "http://127.0.0.1:8080/v1", "local-model");
                case 2 -> applyPreset("openai", "http://127.0.0.1:1234/v1", "local-model");
                case 3 -> applyPreset("openai", "https://api.groq.com/openai/v1", "llama-3.3-70b-versatile");
                case 4 -> applyPreset("openai", "https://api.openai.com/v1", "gpt-4.1-nano");
                case 5 -> applyPreset("openai", "https://openrouter.ai/api/v1", "openai/gpt-4.1-nano");
                case 6 -> applyPreset(
                    "openai",
                    "https://generativelanguage.googleapis.com/v1beta/openai",
                    "gemini-2.5-flash-lite");
                case 7 -> applyPreset("anthropic", "https://api.anthropic.com", "claude-haiku-4-5");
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

  private void chooseOllamaModel() {
    if (detectedOllamaModels.isEmpty()) return;
    String[] models = detectedOllamaModels.toArray(new String[0]);
    new AlertDialog.Builder(this)
        .setTitle("Installed Ollama models on Godseye")
        .setItems(
            models,
            (dialog, which) -> {
              modelField.setText(models[which]);
              selectedProvider = "ollama";
              if (urlField.getText().toString().isBlank()) {
                urlField.setText("http://127.0.0.1:11434");
              }
              refreshProviderFields();
            })
        .setNegativeButton("Cancel", null)
        .show();
  }

  private void loadServerConfig() {
    if (Prefs.endpoint(this).isBlank()) {
      serverStatus.setText(
          "No Godseye server configured yet. Basic offline cleanup works on your phone; configure"
              + " Godseye on the main screen to enable AI cleanup.");
      saveButton.setEnabled(false);
      return;
    }
    serverStatus.setText("Loading server cleanup settings…");
    saveButton.setEnabled(false);
    new Thread(
            () -> {
              try {
                JSONObject cfg = RemoteTranscriber.postprocessConfig(this);
                runOnUiThread(
                    () -> {
                      if (isFinishing() || isDestroyed()) return;
                      applyServerConfig(cfg, true);
                      saveButton.setEnabled(true);
                    });
              } catch (Exception e) {
                runOnUiThread(
                    () -> {
                      if (isFinishing() || isDestroyed()) return;
                      serverStatus.setText(
                          "Could not reach Godseye's /postprocess endpoint. Update and restart"
                              + " hex_server.py on Godseye, and check Tailscale.");
                      saveButton.setEnabled(true);
                    });
              }
            },
            "hex-postprocess-load")
        .start();
  }

  private void applyServerConfig(JSONObject cfg, boolean updateDetected) {
    selectedProvider = cfg.optString("provider", "rules");
    hasSavedApiKey = cfg.optBoolean("has_api_key", false);
    urlField.setText(cfg.optString("base_url", ""));
    modelField.setText(cfg.optString("model", ""));
    apiKeyField.setText("");
    notesField.setText(cfg.optString("custom_instructions", ""));
    if (updateDetected) {
      detectedOllamaModels = new ArrayList<>();
      JSONArray detected = cfg.optJSONArray("detected_ollama_models");
      if (detected != null) {
        for (int i = 0; i < detected.length(); i++) {
          String name = detected.optString(i, "");
          if (!name.isEmpty()) detectedOllamaModels.add(name);
        }
      }
    }
    boolean ready = cfg.optBoolean("ai_configured", false);
    String summary;
    if (ready) {
      summary = "Connected · Active AI: " + selectedProvider + " (" + cfg.optString("model", "") + ")";
    } else if (!detectedOllamaModels.isEmpty()) {
      summary =
          "Connected · Local Ollama detected on Godseye ("
              + detectedOllamaModels.size()
              + " model"
              + (detectedOllamaModels.size() == 1 ? "" : "s")
              + "). Pick Ollama above to enable local AI cleanup.";
    } else {
      summary =
          "Connected · Using built-in rules only. Choose Ollama (local) or an API provider above"
              + " for full Wispr-style AI cleanup.";
    }
    serverStatus.setText(summary);
    refreshProviderFields();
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
                JSONObject saved = RemoteTranscriber.updatePostprocessConfig(this, payload);
                runOnUiThread(
                    () -> {
                      if (isFinishing() || isDestroyed()) return;
                      applyServerConfig(saved, false);
                      saveButton.setEnabled(true);
                      clearKeyButton.setEnabled(true);
                      toast(clearApiKey ? "Saved API key cleared" : "Server AI settings saved");
                    });
              } catch (Exception e) {
                runOnUiThread(
                    () -> {
                      if (isFinishing() || isDestroyed()) return;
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
                      if (isFinishing() || isDestroyed()) return;
                      testButton.setEnabled(true);
                      loadServerConfig();
                      showTestResult(text, backend, ms, error);
                    });
              } catch (Exception e) {
                runOnUiThread(
                    () -> {
                      if (isFinishing() || isDestroyed()) return;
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
