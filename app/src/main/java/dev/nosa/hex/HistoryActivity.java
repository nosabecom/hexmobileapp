package dev.nosa.hex;

import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.widget.*;
import java.text.DateFormat;
import java.util.Date;

public class HistoryActivity extends SettingsScreen {
  private TranscriptHistory history;
  private LinearLayout entries;
  private EditText search;
  private int limit = 100;

  @Override
  public void onCreate(Bundle state) {
    super.onCreate(state);
    history = new TranscriptHistory(this);
    label("H I S T O R Y", 12, 0xffa7bfff);
    label("Your words, saved.", 30, 0xfff6f4f0);
    label("Completed dictations stay on this phone until you delete them, including text that could not be inserted.", 15, 0xffb3adb9);
    search = new EditText(this);
    search.setHint("Search transcripts");
    search.setContentDescription("Search transcripts");
    search.setTextColor(0xfff6f4f0);
    search.setHintTextColor(0xffb3adb9);
    search.setSingleLine(true);
    column.addView(search);
    button("Clear history", () -> new AlertDialog.Builder(this)
        .setTitle("Delete all transcripts?")
        .setMessage("This permanently clears the history saved on this phone.")
        .setNegativeButton("Cancel", null)
        .setPositiveButton("Delete all", (d, w) -> {
          try {
            history.clear();
            MainActivity.pendingTranscript = MainActivity.lastTranscript = null;
            MainActivity.clearLastDictationMetadata();
            if (BubbleService.instance != null) BubbleService.instance.refreshRecovery();
            refresh();
          } catch (android.database.SQLException e) { storageError(); }
        }).show());
    entries = new LinearLayout(this);
    entries.setOrientation(LinearLayout.VERTICAL);
    column.addView(entries);
    search.addTextChangedListener(new TextWatcher() {
      public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
      public void onTextChanged(CharSequence s, int start, int before, int count) {
        limit = 100;
        refresh();
      }
      public void afterTextChanged(Editable e) {}
    });
  }

  @Override
  public void onResume() {
    super.onResume();
    refresh();
  }

  private void refresh() {
    if (entries == null) return;
    entries.removeAllViews();
    try {
      var results = history.search(search.getText().toString(), limit + 1);
      if (results.isEmpty()) {
        TextView empty = new TextView(this);
        empty.setText(search.length() == 0 ? "No dictations yet. Your next completed dictation will appear here."
            : "No matching transcripts.");
        empty.setTextColor(0xffb3adb9);
        empty.setPadding(0, dp(24), 0, dp(24));
        entries.addView(empty);
      }
      for (int i = 0; i < Math.min(limit, results.size()); i++) {
        var entry = results.get(i);
        Button row = new Button(this);
        row.setAllCaps(false);
        row.setGravity(android.view.Gravity.START | android.view.Gravity.CENTER_VERTICAL);
        row.setTextColor(0xfff6f4f0);
        String preview = entry.text().isBlank() ? "(Empty after customizations)" : entry.text();
        if (preview.length() > 180) preview = preview.substring(0, 180) + "…";
        String header =
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                    .format(new Date(entry.createdAt()))
                + " · "
                + entry.mode();
        if (!entry.error().isBlank() && !entry.mode().contains("partial")) {
          header += " · AI fallback";
        }
        row.setText(header + "\n" + preview);
        row.setPadding(dp(12), dp(16), dp(12), dp(16));
        entries.addView(row, new LinearLayout.LayoutParams(-1, -2));
        row.setOnClickListener(v -> show(entry));
      }
      if (results.size() > limit) {
        Button more = new Button(this);
        more.setText("Load older transcripts");
        entries.addView(more);
        more.setOnClickListener(v -> { limit += 100; refresh(); });
      }
    } catch (android.database.SQLException e) { storageError(); }
  }

  private void show(TranscriptHistory.Entry entry) {
    final TranscriptHistory.Entry[] current = {entry};
    LinearLayout container = new LinearLayout(this);
    container.setOrientation(LinearLayout.VERTICAL);
    container.setPadding(dp(20), dp(12), dp(20), dp(12));

    TextView errorNote = new TextView(this);
    errorNote.setTextColor(0xfff5c26b);
    errorNote.setTextSize(13);
    errorNote.setPadding(0, 0, 0, dp(8));
    if (entry.error().isBlank()) {
      errorNote.setVisibility(android.view.View.GONE);
    } else {
      errorNote.setText("AI cleanup note: " + entry.error());
    }
    container.addView(errorNote);

    Button retryBtn = new Button(this);
    retryBtn.setAllCaps(false);
    boolean canRetry = !entry.original().isBlank() && !Prefs.endpoint(this).isBlank();
    retryBtn.setVisibility(canRetry ? android.view.View.VISIBLE : android.view.View.GONE);
    retryBtn.setText(
        (!entry.error().isBlank() || !entry.mode().contains("AI"))
            ? "Retry AI cleanup"
            : "Re-run AI cleanup");
    container.addView(retryBtn);

    TextView text = new TextView(this);
    text.setText(entry.text());
    text.setTextIsSelectable(true);
    text.setTextSize(17);
    text.setPadding(0, dp(8), 0, dp(4));
    ScrollView scroll = new ScrollView(this);
    scroll.addView(text);
    container.addView(scroll, new LinearLayout.LayoutParams(-1, -2));

    AlertDialog dialog =
        new AlertDialog.Builder(this)
            .setTitle("Saved transcript · " + entry.mode())
            .setView(container)
            .setPositiveButton(
                "Copy", (d, w) -> MainActivity.copyTranscript(this, current[0].text()))
            .setNeutralButton("More", (d, w) -> actions(current[0]))
            .setNegativeButton("Close", null)
            .show();

    retryBtn.setOnClickListener(
        v -> runRetryForEntry(current, dialog, retryBtn, errorNote, text));
  }

  private void runRetryForEntry(
      TranscriptHistory.Entry[] current,
      AlertDialog dialog,
      Button retryBtn,
      TextView errorNote,
      TextView textView) {
    TranscriptHistory.Entry target = current[0];
    if (retryBtn != null) {
      retryBtn.setEnabled(false);
      retryBtn.setText("Retrying AI cleanup…");
    }
    new Thread(
            () -> {
              DictationService.AiRetryOutcome outcome =
                  DictationService.retryAiCleanup(
                      this, target.id(), target.original(), target.text(), target.mode());
              runOnUiThread(
                  () -> {
                    if (isFinishing() || isDestroyed()) return;
                    TranscriptHistory.Entry updated =
                        new TranscriptHistory.Entry(
                            target.id(),
                            target.createdAt(),
                            outcome.text(),
                            target.original(),
                            outcome.mode().isBlank() ? target.mode() : outcome.mode(),
                            target.engine(),
                            outcome.error());
                    current[0] = updated;
                    refresh();
                    Toast.makeText(this, outcome.message(), Toast.LENGTH_LONG).show();
                    if (dialog != null && dialog.isShowing()) {
                      dialog.setTitle("Saved transcript · " + updated.mode());
                      if (textView != null) textView.setText(updated.text());
                      if (errorNote != null) {
                        if (updated.error().isBlank()) {
                          errorNote.setVisibility(android.view.View.GONE);
                        } else {
                          errorNote.setText("AI cleanup note: " + updated.error());
                          errorNote.setVisibility(android.view.View.VISIBLE);
                        }
                      }
                      if (retryBtn != null) {
                        retryBtn.setEnabled(true);
                        retryBtn.setText(
                            (!updated.error().isBlank() || !updated.mode().contains("AI"))
                                ? "Retry AI cleanup"
                                : "Re-run AI cleanup");
                      }
                    }
                  });
            },
            "hex-history-ai-retry")
        .start();
  }

  private void actions(TranscriptHistory.Entry entry) {
    java.util.ArrayList<String> list = new java.util.ArrayList<>();
    list.add("Copy");
    list.add("Share");
    list.add("Correct for fine-tune");
    if (!entry.original().isBlank() && !Prefs.endpoint(this).isBlank()) {
      list.add("Retry AI cleanup");
    }
    if (!entry.text().equals(entry.original())) {
      list.add("View original");
    }
    list.add("Delete");
    String[] actions = list.toArray(new String[0]);
    new AlertDialog.Builder(this).setTitle("Saved transcript")
        .setItems(actions, (d, which) -> {
          switch (actions[which]) {
            case "Copy" -> {
              MainActivity.copyTranscript(this, entry.text());
              Toast.makeText(this, "Transcript copied", Toast.LENGTH_SHORT).show();
            }
            case "Share" -> startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND)
                .setType("text/plain").putExtra(Intent.EXTRA_TEXT, entry.text()), "Share transcript"));
            case "Correct for fine-tune" -> showCorrectionDialog(entry);
            case "Retry AI cleanup" -> {
              Toast.makeText(this, "Retrying AI cleanup…", Toast.LENGTH_SHORT).show();
              runRetryForEntry(new TranscriptHistory.Entry[] {entry}, null, null, null, null);
            }
            case "View original" -> new AlertDialog.Builder(this).setTitle("Raw transcript (before cleanup)")
                .setMessage(entry.original()).setPositiveButton("Copy original", (a, b) ->
                    MainActivity.copyTranscript(this, entry.original())).setNegativeButton("Close", null).show();
            case "Delete" -> new AlertDialog.Builder(this).setTitle("Delete transcript?")
                .setNegativeButton("Cancel", null).setPositiveButton("Delete", (a, b) -> {
                  try {
                    history.delete(entry.id());
                    if (entry.text().equals(MainActivity.lastTranscript)) MainActivity.lastTranscript = null;
                    if (entry.text().equals(MainActivity.pendingTranscript)) MainActivity.pendingTranscript = null;
                    if (entry.id() == MainActivity.lastHistoryId) MainActivity.clearLastDictationMetadata();
                    if (BubbleService.instance != null) BubbleService.instance.refreshRecovery();
                    refresh();
                  } catch (android.database.SQLException e) { storageError(); }
                }).show();
          }
        }).setNegativeButton("Close", null).show();
  }

  private void showCorrectionDialog(TranscriptHistory.Entry entry) {
    EditText input = new EditText(this);
    input.setText(entry.text());
    input.setSelection(input.getText().length());
    input.setTextSize(16);
    input.setMinLines(3);
    int pad = dp(16);
    LinearLayout wrap = new LinearLayout(this);
    wrap.setOrientation(LinearLayout.VERTICAL);
    wrap.setPadding(pad, pad / 2, pad, pad / 2);
    wrap.addView(input);
    new AlertDialog.Builder(this)
        .setTitle("Log correction for fine-tune")
        .setMessage("Edit what this should have been. Hex saves it and sends the correction to Godseye.")
        .setView(wrap)
        .setNegativeButton("Cancel", null)
        .setPositiveButton(
            "Save & log",
            (d, w) -> {
              String corrected = input.getText().toString().trim();
              if (corrected.isEmpty() || corrected.equals(entry.text().trim())) {
                Toast.makeText(this, "No changes made.", Toast.LENGTH_SHORT).show();
                return;
              }
              try {
                history.update(entry.id(), corrected, entry.mode() + " · Corrected", entry.error());
              } catch (android.database.SQLException ignored) {
              }
              TrainingLogger.logCorrection(
                  this,
                  "",
                  entry.id(),
                  "",
                  "manual_history_edit",
                  entry.original(),
                  entry.text(),
                  corrected,
                  "",
                  "",
                  0L,
                  CorrectionTracker.similarity(entry.text(), corrected));
              refresh();
              Toast.makeText(this, "Correction logged for fine-tuning.", Toast.LENGTH_SHORT).show();
            })
        .show();
  }

  private void storageError() {
    Toast.makeText(this, "Could not access transcript history. Check available phone storage.", Toast.LENGTH_LONG).show();
  }

  @Override
  public void onDestroy() {
    if (history != null) history.close();
    super.onDestroy();
  }
}
