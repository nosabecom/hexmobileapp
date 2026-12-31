package dev.nosa.hex;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.InputMethod;
import android.annotation.TargetApi;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.SurroundingText;
import java.util.Objects;

/** Uses the editor's input connection when accessibility hides focus or selection. */
@TargetApi(33)
final class EditorInput extends InputMethod {
  private static final int CONTEXT = 4096;
  private final Runnable onStateChanged;
  private long generation;

  record Snapshot(long generation, AccessibilityInputConnection connection, SurroundingText text) {}

  EditorInput(AccessibilityService service, Runnable onStateChanged) {
    super(service);
    this.onStateChanged = onStateChanged;
  }

  @Override
  public void onStartInput(EditorInfo info, boolean restarting) {
    super.onStartInput(info, restarting);
    generation++;
    onStateChanged.run();
  }

  @Override
  public void onFinishInput() {
    super.onFinishInput();
    generation++;
    onStateChanged.run();
  }

  boolean isEligible(String foregroundPackage) {
    EditorInfo info = getCurrentInputEditorInfo();
    return getCurrentInputStarted()
        && info != null
        && getCurrentInputConnection() != null
        && EditorFocus.isEligibleInput(info.packageName, info.inputType, foregroundPackage);
  }

  Snapshot capture(AccessibilityNodeInfo node, String foregroundPackage) {
    EditorInfo info = getCurrentInputEditorInfo();
    if (!getCurrentInputStarted() || info == null) return null;
    if (node != null) {
      if (!BubbleService.eligible(node)
          || !Objects.equals(info.packageName, String.valueOf(node.getPackageName()))
          || EditorFocus.isPasswordInputType(info.inputType)) return null;
    } else if (!EditorFocus.isEligibleInput(info.packageName, info.inputType, foregroundPackage)) {
      return null;
    }
    AccessibilityInputConnection connection = getCurrentInputConnection();
    if (connection == null) return null;
    SurroundingText text = connection.getSurroundingText(CONTEXT, CONTEXT, 0);
    if (text == null || text.getOffset() < 0 || text.getSelectionStart() < 0
        || text.getSelectionEnd() < 0 || text.getSelectionStart() > text.getText().length()
        || text.getSelectionEnd() > text.getText().length()) return null;
    return new Snapshot(generation, connection, text);
  }

  BubbleService.Insertion insert(
      AccessibilityNodeInfo node,
      String foregroundPackage,
      Snapshot snapshot,
      String transcript) {
    if (snapshot == null || snapshot.generation() != generation)
      return BubbleService.Insertion.REJECTED;
    Snapshot current = capture(node, foregroundPackage);
    if (current == null || current.generation() != snapshot.generation()
        || !sameText(snapshot.text(), current.text())) return BubbleService.Insertion.REJECTED;
    SurroundingText before = snapshot.text();
    TextInsertion.Result edit = TextInsertion.insert(before.getText().toString(),
        before.getSelectionStart(), before.getSelectionEnd(), transcript);
    // Use the captured connection, so an asynchronous focus change cannot redirect this edit.
    snapshot.connection().commitText(transcript, 1, null);
    // A commit is asynchronous and has no return value. Never issue a second insertion
    // if the editor accepts the request but its result cannot be confirmed yet.
    SurroundingText after = snapshot.connection().getSurroundingText(
        CONTEXT + transcript.length(), CONTEXT, 0);
    return after != null && after.getOffset() == before.getOffset()
        && after.getSelectionStart() == edit.cursor() && after.getSelectionEnd() == edit.cursor()
        && Objects.equals(edit.text(), after.getText().toString())
        ? BubbleService.Insertion.CONFIRMED : BubbleService.Insertion.ACCEPTED;
  }

  static String[] contextSnippet(Snapshot snapshot, int maxChars) {
    if (snapshot == null || snapshot.text() == null) return new String[] {"", ""};
    SurroundingText st = snapshot.text();
    String full = st.getText().toString();
    int a = Math.max(0, Math.min(full.length(), Math.min(st.getSelectionStart(), st.getSelectionEnd())));
    int b = Math.max(0, Math.min(full.length(), Math.max(st.getSelectionStart(), st.getSelectionEnd())));
    String before = full.substring(Math.max(0, a - maxChars), a);
    String after = full.substring(b, Math.min(full.length(), b + maxChars));
    return new String[] {before, after};
  }

  String readTextForGeneration(long expectedGeneration) {
    if (expectedGeneration != generation || !getCurrentInputStarted()) return null;
    EditorInfo info = getCurrentInputEditorInfo();
    if (info == null || EditorFocus.isPasswordInputType(info.inputType)) return null;
    AccessibilityInputConnection connection = getCurrentInputConnection();
    if (connection == null) return null;
    SurroundingText st = connection.getSurroundingText(CONTEXT, CONTEXT, 0);
    return st == null || st.getText() == null ? null : st.getText().toString();
  }

  String currentPackageForGeneration(long expectedGeneration) {
    if (expectedGeneration != generation || !getCurrentInputStarted()) return null;
    EditorInfo info = getCurrentInputEditorInfo();
    return info == null || info.packageName == null ? "" : info.packageName;
  }

  private static boolean sameText(SurroundingText a, SurroundingText b) {
    return a.getOffset() == b.getOffset() && a.getSelectionStart() == b.getSelectionStart()
        && a.getSelectionEnd() == b.getSelectionEnd()
        && Objects.equals(a.getText().toString(), b.getText().toString());
  }
}
