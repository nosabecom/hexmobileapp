package dev.nosa.hex;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.*;
import android.graphics.PixelFormat;
import android.os.*;
import android.view.*;
import android.view.accessibility.*;
import android.widget.*;
import java.util.ArrayDeque;
import java.util.Objects;

public class BubbleService extends AccessibilityService {
  static volatile BubbleService instance;
  private final Handler handler = new Handler(Looper.getMainLooper());
  private WindowManager wm;
  private LinearLayout overlay;
  private DotScopeView bubble;
  private RetryView retry;
  private WindowManager.LayoutParams params;
  private AccessibilityNodeInfo target;
  private String original;
  private int start, end;
  private int replaceStart, replaceEnd;
  private byte[] retryAudio;
  private String retryEngine;
  private String retryBefore = "";
  private String retryAfter = "";
  private AccessibilityNodeInfo retryTarget;
  private RetryEdit retryEdit;
  private EditorInput.Snapshot inputSnapshot;
  private boolean busy;
  private long generation;
  private boolean starting;
  private String bubbleState = "idle";
  private Runnable hold;
  private Runnable settleCollapse;
  private CorrectionTracker.Session correctionSession;
  private AccessibilityNodeInfo watchedNode;
  private long watchedInputGeneration = -1L;
  private final Runnable correctionSettle = this::finalizeCorrectionWatch;
  private final Runnable correctionExpiry = this::finalizeCorrectionWatch;
  private final Runnable correctionPoll =
      new Runnable() {
        @Override
        public void run() {
          if (correctionSession == null || correctionSession.isFinished()) return;
          checkWatchedField();
          if (correctionSession != null && !correctionSession.isFinished()) {
            handler.postDelayed(this, 1500L);
          }
        }
      };
  private final SharedPreferences.OnSharedPreferenceChangeListener appearanceListener =
      (prefs, key) -> {
        if ("bubbleSize".equals(key) || "bubbleTransparency".equals(key)
            || "keepScreenOn".equals(key))
          handler.post(this::refreshAppearance);
      };
  private final BroadcastReceiver screenOff =
      new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
          finalizeCorrectionWatch();
          cancel();
          hide();
        }
      };
  private final EditorFocus.RefreshScheduler refreshScheduler =
      new EditorFocus.RefreshScheduler();
  private final Runnable refresh =
      () -> {
        refreshScheduler.markFired();
        updateFocus();
      };

  @Override
  protected void onServiceConnected() {
    instance = this;
    if (Build.VERSION.SDK_INT >= 33) {
      var info = getServiceInfo();
      if (info != null) {
        info.flags |=
            android.accessibilityservice.AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR;
        setServiceInfo(info);
      }
    }
    registerReceiver(screenOff, new IntentFilter(Intent.ACTION_SCREEN_OFF));
    wm = getSystemService(WindowManager.class);
    Prefs.get(this).registerOnSharedPreferenceChangeListener(appearanceListener);
    updateFocus();
  }

  @Override
  @android.annotation.TargetApi(33)
  public android.accessibilityservice.InputMethod onCreateInputMethod() {
    return new EditorInput(this, this::scheduleRefresh);
  }

  private EditorInput.Snapshot captureInput(AccessibilityNodeInfo node) {
    if (Build.VERSION.SDK_INT < 33 || !(getInputMethod() instanceof EditorInput input)) return null;
    return input.capture(node, node == null ? foregroundAppPackage() : null);
  }

  private boolean hasEligibleInput() {
    return Build.VERSION.SDK_INT >= 33
        && getInputMethod() instanceof EditorInput input
        && input.isEligible(foregroundAppPackage());
  }

  void scheduleRefresh() {
    long delay = refreshScheduler.schedule(SystemClock.uptimeMillis());
    if (delay < 0) return;
    handler.removeCallbacks(refresh);
    handler.postDelayed(refresh, delay);
  }

  @Override
  public void onAccessibilityEvent(AccessibilityEvent e) {
    if (correctionSession != null && !correctionSession.isFinished()) {
      int type = e == null ? 0 : e.getEventType();
      if (type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
          || type == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED
          || type == AccessibilityEvent.TYPE_VIEW_FOCUSED
          || type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
          || type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
        checkWatchedField();
      }
    }
    scheduleRefresh();
  }

  String currentForegroundPackage() {
    String pkg = foregroundAppPackage();
    return pkg == null ? "" : pkg;
  }

  private AccessibilityNodeInfo resolveFocused(AccessibilityNodeInfo node) {
    if (node == null || eligible(node) || isBlockedNode(node)) return node;
    ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
    for (int i = 0; i < node.getChildCount(); i++) {
      AccessibilityNodeInfo child = node.getChild(i);
      if (child != null) queue.add(child);
    }
    AccessibilityNodeInfo match = null;
    int visited = 0;
    while (!queue.isEmpty() && visited < 64) {
      AccessibilityNodeInfo current = queue.remove();
      visited++;
      if (match == null
          && (eligible(current) || (isBlockedNode(current) && current.isFocused()))) {
        match = current;
        continue;
      }
      if (match == null) {
        for (int i = 0; i < current.getChildCount() && visited + queue.size() < 64; i++) {
          AccessibilityNodeInfo child = current.getChild(i);
          if (child != null) queue.add(child);
        }
      }
      current.recycle();
    }
    while (!queue.isEmpty()) queue.remove().recycle();
    if (match != null) {
      node.recycle();
      return match;
    }
    return node;
  }

  private AccessibilityNodeInfo focused() {
    AccessibilityNodeInfo direct = resolveFocused(findFocus(AccessibilityNodeInfo.FOCUS_INPUT));
    if (eligible(direct) || isBlockedNode(direct)) return direct;
    AccessibilityNodeInfo fallback = direct;

    var windows = getWindows();
    if (windows != null) {
      try {
        for (boolean focusedOnly : new boolean[] {true, false}) {
          for (AccessibilityWindowInfo window : windows) {
            if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
            if (focusedOnly ? !window.isFocused() : (window.isFocused() || !window.isActive()))
              continue;
            AccessibilityNodeInfo root = window.getRoot();
            if (root == null) continue;
            AccessibilityNodeInfo candidate =
                resolveFocused(root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT));
            root.recycle();
            if (eligible(candidate) || isBlockedNode(candidate)) {
              if (fallback != null) fallback.recycle();
              return candidate;
            }
            if (fallback == null) fallback = candidate;
            else if (candidate != null) candidate.recycle();
          }
        }
      } finally {
        for (AccessibilityWindowInfo window : windows) window.recycle();
      }
    }

    AccessibilityNodeInfo root = getRootInActiveWindow();
    if (root != null) {
      AccessibilityNodeInfo candidate =
          resolveFocused(root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT));
      root.recycle();
      if (eligible(candidate) || isBlockedNode(candidate)) {
        if (fallback != null) fallback.recycle();
        return candidate;
      }
      if (fallback == null) fallback = candidate;
      else if (candidate != null) candidate.recycle();
    }
    return fallback;
  }

  private String foregroundAppPackage() {
    var windows = getWindows();
    if (windows == null) return null;
    String activePkg = null;
    boolean sawFocusedApp = false;
    try {
      for (AccessibilityWindowInfo window : windows) {
        if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
        boolean focusedWindow = window.isFocused();
        if (focusedWindow) sawFocusedApp = true;
        AccessibilityNodeInfo root = window.getRoot();
        if (root == null) continue;
        CharSequence pkg = root.getPackageName();
        root.recycle();
        if (pkg == null || pkg.length() == 0) continue;
        String name = pkg.toString();
        if (focusedWindow) return name;
        if (window.isActive() && activePkg == null) activePkg = name;
      }
    } finally {
      for (AccessibilityWindowInfo window : windows) window.recycle();
    }
    return sawFocusedApp ? null : activePkg;
  }

  private static int selection(AccessibilityNodeInfo node, boolean start) {
    return fieldText(node).isEmpty()
        ? 0
        : start ? node.getTextSelectionStart() : node.getTextSelectionEnd();
  }

  static String fieldText(AccessibilityNodeInfo node) {
    return node.isShowingHintText() || node.getText() == null ? "" : node.getText().toString();
  }

  static boolean isBlockedNode(AccessibilityNodeInfo node) {
    return node != null
        && (node.isPassword()
            || EditorFocus.isSelfPackage(node.getPackageName())
            || (node.isEditable() && !node.isEnabled()));
  }

  static boolean eligible(AccessibilityNodeInfo node) {
    return node != null
        && node.isEditable()
        && node.isEnabled()
        && node.isVisibleToUser()
        && node.isFocused()
        && !node.isPassword()
        && !EditorFocus.isSelfPackage(node.getPackageName());
  }

  private void updateFocus() {
    if (getSystemService(KeyguardManager.class).isKeyguardLocked()) {
      cancel();
      hide();
      return;
    }
    if (busy) return;
    AccessibilityNodeInfo node = focused();
    boolean show = eligible(node) || (!isBlockedNode(node) && hasEligibleInput());
    if (node != null) node.recycle();
    if (show) show();
    else hide();
  }

  private int dp(int n) {
    return (int) (n * getResources().getDisplayMetrics().density);
  }

  private void show() {
    if (bubble != null) return;
    RemoteTranscriber.prepareInBackground(this);
    bubble = new DotScopeView(this);
    retry = new RetryView(this);
    retry.setVisibility(retryAudio == null ? View.GONE : View.VISIBLE);
    retry.setOnClickListener(v -> retryRecording());
    overlay = new LinearLayout(this);
    overlay.setOrientation(LinearLayout.HORIZONTAL);
    overlay.setGravity(Gravity.CENTER_VERTICAL);
    overlay.addView(retry, new LinearLayout.LayoutParams(bubbleDimension(48), bubbleDimension(56)));
    overlay.addView(bubble, new LinearLayout.LayoutParams(bubbleDimension(56), bubbleDimension(56)));
    bubbleState = "idle";
    bubble.appearance(Prefs.bubbleSize(this) / 100f, 1 - Prefs.bubbleTransparency(this) / 100f);
    retry.appearance(Prefs.bubbleSize(this) / 100f, 1 - Prefs.bubbleTransparency(this) / 100f);
    refreshRecovery();
    params =
        new WindowManager.LayoutParams(
            bubbleDimension(56) + (retryAudio == null ? 0 : bubbleDimension(48)),
            bubbleDimension(56),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT);
    params.gravity = Gravity.TOP | Gravity.LEFT;
    var bounds = wm.getCurrentWindowMetrics().getBounds();
    params.x = Prefs.get(this).getInt("bubbleX", bounds.width() - bubbleDimension(56) - dp(12))
        - (retryAudio == null ? 0 : bubbleDimension(48));
    params.y = Prefs.get(this).getInt("bubbleY", bounds.height() / 3);
    clamp();
    bubble.setOnClickListener(
        v -> {
          if (busy) {
            if (starting) cancel();
            else DictationService.stopCapture();
          } else if (captureTarget()) {
            long session = generation;
            RemoteTranscriber.prepareInBackground(this);
            handler.postDelayed(
                () -> {
                  if (isStarting(session)) {
                    cancel();
                    message("Microphone did not start. Tap to retry.");
                  }
                },
                4000);
            try {
              startCapture(session);
            } catch (RuntimeException error) {
              fail("Could not start the microphone. Check microphone access in Hex.");
            }
          }
        });
    bubble.setOnLongClickListener(
        v -> {
          if (busy) cancel();
          else retryTranscript();
          v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
          return true;
        });
    bubble.setOnTouchListener(
        new View.OnTouchListener() {
          float x, y;
          int initialX, initialY;
          boolean moved, held;

          public boolean onTouch(View v, MotionEvent event) {
            switch (event.getActionMasked()) {
              case MotionEvent.ACTION_DOWN:
                clearHold();
                x = event.getRawX();
                y = event.getRawY();
                initialX = params.x;
                initialY = params.y;
                moved = held = false;
                boolean cancelOnHold = busy;
                hold =
                    () -> {
                      held = true;
                      // A result can arrive while the finger is down. A cancellation gesture
                      // must never turn into a second paste of that newly delivered result.
                      if (cancelOnHold) {
                        cancel();
                        v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                      } else v.performLongClick();
                    };
                handler.postDelayed(hold, 600);
                return true;
              case MotionEvent.ACTION_MOVE:
                if (Math.hypot(event.getRawX() - x, event.getRawY() - y) > dp(8)) {
                  moved = true;
                  clearHold();
                }
                if (moved && !held) {
                  params.x = initialX + (int) (event.getRawX() - x);
                  params.y = initialY + (int) (event.getRawY() - y);
                  clamp();
                  wm.updateViewLayout(overlay, params);
                }
                return true;
              case MotionEvent.ACTION_UP:
                clearHold();
                if (moved && !held)
                  Prefs.get(BubbleService.this)
                      .edit()
                      .putInt("bubbleX", params.x + (retry.getVisibility() == View.VISIBLE ? bubbleDimension(48) : 0))
                      .putInt("bubbleY", params.y)
                      .apply();
                else if (!held && !moved) v.performClick();
                return true;
              case MotionEvent.ACTION_CANCEL:
                clearHold();
                return true;
            }
            return false;
          }
        });
    wm.addView(overlay, params);
  }

  private void clearHold() {
    if (hold != null) handler.removeCallbacks(hold);
    hold = null;
  }

  private String[] cursorContext() {
    if (!Prefs.contextAware(this)) return new String[] {"", ""};
    if (original != null && validSelection(original, replaceStart, replaceEnd)) {
      int a = Math.min(replaceStart, replaceEnd);
      int b = Math.max(replaceStart, replaceEnd);
      return new String[] {
        original.substring(Math.max(0, a - 120), a),
        original.substring(b, Math.min(original.length(), b + 120))
      };
    }
    if (Build.VERSION.SDK_INT >= 33 && inputSnapshot != null) {
      return EditorInput.contextSnippet(inputSnapshot, 120);
    }
    return new String[] {"", ""};
  }

  // The enabled accessibility service has the system binding's microphone capability.
  // Starting directly keeps the editor resumed; even a transparent activity pauses it.
  void startCapture(long session) {
    if (!isStarting(session)) return;
    if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
      fail("Open Hex and allow microphone access first.");
      return;
    }
    String[] ctx = cursorContext();
    startForegroundService(
        new Intent(this, DictationService.class)
            .putExtra("session", session)
            .putExtra("contextBefore", ctx[0])
            .putExtra("contextAfter", ctx[1]));
  }

  void refreshRecovery() {
    if (bubble == null) return;
    bubble.recoverable(MainActivity.pendingTranscript != null);
    if (!busy)
      bubble.setContentDescription(
          "Hex: tap to dictate; drag to move; hold to paste last transcript"
              + (MainActivity.pendingTranscript != null ? "; transcript waiting" : ""));
  }

  private void clamp() {
    var b = wm.getCurrentWindowMetrics().getBounds();
    params.x = Math.max(0, Math.min(params.x, b.width() - params.width));
    params.y =
        Math.max(
            dp(28), Math.min(params.y, b.height() - Math.max(dp(100), params.height + dp(28))));
  }

  private int bubbleDimension(int base) {
    return dp(Math.max(48, Math.round(base * Prefs.bubbleSize(this) / 100f)));
  }

  private void refreshAppearance() {
    if (bubble == null) return;
    // The visible overlay owns this flag, so removing it also releases the screen.
    // An idle bubble must never keep another app awake indefinitely.
    if (busy && Prefs.keepScreenOn(this))
      params.flags |= WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
    else params.flags &= ~WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
    int width =
        bubbleDimension(
            bubbleState.equals("recording")
                ? 156
                : (bubbleState.equals("processing") || bubbleState.equals("done") || bubbleState.equals("failed"))
                    ? 112
                    : bubbleState.equals("starting") ? 76 : 56);
    boolean canRetry = !busy && retryAudio != null;
    int totalWidth = width + (canRetry ? bubbleDimension(48) : 0);
    params.x += params.width - totalWidth;
    params.width = totalWidth;
    params.height = bubbleDimension(56);
    bubble.setLayoutParams(new LinearLayout.LayoutParams(width, params.height));
    retry.setLayoutParams(new LinearLayout.LayoutParams(bubbleDimension(48), params.height));
    retry.setVisibility(canRetry ? View.VISIBLE : View.GONE);
    bubble.appearance(Prefs.bubbleSize(this) / 100f, 1 - Prefs.bubbleTransparency(this) / 100f);
    retry.appearance(Prefs.bubbleSize(this) / 100f, 1 - Prefs.bubbleTransparency(this) / 100f);
    clamp();
    wm.updateViewLayout(overlay, params);
  }

  boolean captureTarget() {
    return captureTarget(true);
  }

  private boolean captureTarget(boolean newRecording) {
    finalizeCorrectionWatch();
    AccessibilityNodeInfo node = focused();
    if (eligible(node)) {
      if (newRecording) clearRecording();
      clearTarget();
      target = node;
      original = fieldText(node);
      start = selection(node, true);
      end = selection(node, false);
      replaceStart = start;
      replaceEnd = end;
      if (!validSelection(original, start, end)) inputSnapshot = captureInput(node);
    } else if (!isBlockedNode(node) && hasEligibleInput()) {
      if (node != null) node.recycle();
      if (newRecording) clearRecording();
      clearTarget();
      start = end = replaceStart = replaceEnd = -1;
      inputSnapshot = captureInput(null);
    } else {
      if (node != null) node.recycle();
      return false;
    }
    busy = true;
    starting = true;
    generation = SystemClock.elapsedRealtimeNanos();
    state("starting");
    return true;
  }

  void retainRecording(byte[] audio, String engine) {
    retryAudio = audio;
    retryEngine = engine;
    String[] ctx = cursorContext();
    retryBefore = ctx[0];
    retryAfter = ctx[1];
    if (retryTarget != null) retryTarget.recycle();
    retryTarget = target == null ? null : AccessibilityNodeInfo.obtain(target);
    retryEdit = RetryEdit.captured(original, start, end);
  }

  void retryRecording() {
    if (busy || retryAudio == null || getSystemService(KeyguardManager.class).isKeyguardLocked()) return;
    if (!captureTarget(false)) return;
    // Retry may finish after an edit or a focus change. Only replace the original words
    // if the same field still contains the exact text and cursor we last confirmed.
    if (retryTarget != null && retryTarget.equals(target) && retryEdit != null
        && retryEdit.matches(original, start, end)) {
      replaceStart = retryEdit.from();
      replaceEnd = retryEdit.to();
    } else {
      clearTarget();
      retryEdit = null;
    }
    starting = false;
    state("…");
    DictationService.retryRecording(
        this, generation, retryAudio, retryEngine, retryBefore, retryAfter);
  }

  private void clearRecording() {
    retryAudio = null;
    retryEngine = null;
    retryBefore = "";
    retryAfter = "";
    retryEdit = null;
    if (retryTarget != null) retryTarget.recycle();
    retryTarget = null;
  }

  long sessionId() {
    return generation;
  }

  boolean isCurrentSession(long session) {
    return busy
        && generation == session
        && !getSystemService(KeyguardManager.class).isKeyguardLocked();
  }

  boolean isStarting(long session) {
    return isCurrentSession(session) && starting;
  }

  void state(String text) {
    if (settleCollapse != null) {
      handler.removeCallbacks(settleCollapse);
      settleCollapse = null;
    }
    if (text.equals("■")) starting = false;
    if (bubble != null) {
      String state =
          text.equals("■")
              ? "recording"
              : text.equals("…")
                  ? "processing"
                  : text.equals("starting")
                      ? "starting"
                      : text.equals("done")
                          ? "done"
                          : text.equals("failed") ? "failed" : "idle";
      bubbleState = state;
      refreshAppearance();
      bubble.state(state);
      bubble.setContentDescription(
          "Hex: "
              + (state.equals("recording")
                  ? "recording, tap to stop"
                  : state.equals("processing")
                      ? "transcribing, hold to cancel"
                      : state.equals("starting")
                          ? "starting microphone, tap to cancel"
                          : "tap to dictate; hold to paste last transcript"));
      refreshRecovery();
      if (state.equals("done") || state.equals("failed")) {
        settleCollapse = () -> {
          settleCollapse = null;
          if (!busy && (bubbleState.equals("done") || bubbleState.equals("failed"))) {
            bubbleState = "idle";
            refreshAppearance();
          }
        };
        handler.postDelayed(settleCollapse, state.equals("done") ? 380 : 420);
      }
    }
  }

  void level(float level) {
    if (bubble != null) bubble.level(level);
  }

  void deliver(String transcript) {
    deliver(transcript, "", "", -1L);
  }

  void deliver(String transcript, String rawOriginal, String transcriptionId, long historyId) {
    if (!busy) return;
    boolean inserted = false;
    AccessibilityNodeInfo watchNode = null;
    long watchInputGen = -1L;
    String watchPrefix = "";
    String watchSuffix = "";
    String watchPkg = "";
    AccessibilityNodeInfo current = focused();
    if (transcript != null && !transcript.isBlank()) {
      if (target != null
          && eligible(current)
          && target.refresh()
          && current.equals(target)
          && Objects.equals(original, fieldText(current))
          && selection(current, true) == start
          && selection(current, false) == end) {
        if (validSelection(original, replaceStart, replaceEnd)) {
          int a = Math.min(replaceStart, replaceEnd);
          int b = Math.max(replaceStart, replaceEnd);
          watchPrefix = original.substring(0, a);
          watchSuffix = original.substring(b);
          inserted =
              insertAtSelection(current, replaceStart, replaceEnd, transcript)
                  == Insertion.CONFIRMED;
          if (inserted) {
            watchNode = AccessibilityNodeInfo.obtain(current);
            watchPkg = current.getPackageName() == null ? "" : current.getPackageName().toString();
          }
        } else {
          if (Build.VERSION.SDK_INT >= 33 && inputSnapshot != null && inputSnapshot.text() != null) {
            String full = inputSnapshot.text().getText().toString();
            int a = Math.max(0, Math.min(full.length(), Math.min(inputSnapshot.text().getSelectionStart(), inputSnapshot.text().getSelectionEnd())));
            int b = Math.max(0, Math.min(full.length(), Math.max(inputSnapshot.text().getSelectionStart(), inputSnapshot.text().getSelectionEnd())));
            watchPrefix = full.substring(0, a);
            watchSuffix = full.substring(b);
            watchInputGen = inputSnapshot.generation();
          }
          Insertion ins = insertWithInput(current, inputSnapshot, transcript);
          inserted = ins == Insertion.CONFIRMED;
          if (ins != Insertion.REJECTED) {
            watchNode = AccessibilityNodeInfo.obtain(current);
            watchPkg = current.getPackageName() == null ? "" : current.getPackageName().toString();
          }
        }
      } else if (target == null
          && inputSnapshot != null
          && !isBlockedNode(current)
          && hasEligibleInput()) {
        if (Build.VERSION.SDK_INT >= 33 && inputSnapshot.text() != null) {
          String full = inputSnapshot.text().getText().toString();
          int a = Math.max(0, Math.min(full.length(), Math.min(inputSnapshot.text().getSelectionStart(), inputSnapshot.text().getSelectionEnd())));
          int b = Math.max(0, Math.min(full.length(), Math.max(inputSnapshot.text().getSelectionStart(), inputSnapshot.text().getSelectionEnd())));
          watchPrefix = full.substring(0, a);
          watchSuffix = full.substring(b);
          watchInputGen = inputSnapshot.generation();
        }
        Insertion ins = insertWithInput(null, inputSnapshot, transcript);
        inserted = ins == Insertion.CONFIRMED;
        if (ins != Insertion.REJECTED && watchInputGen >= 0) {
          watchPkg = currentForegroundPackage();
        } else {
          watchInputGen = -1L;
        }
      }
    }
    // Retry is only offered when transcription actually fails; clear retained audio once delivered.
    clearRecording();
    if (current != null) current.recycle();
    boolean hadTranscript = transcript != null && !transcript.isBlank();
    if (!hadTranscript) message("No speech detected. Try again.");
    else {
      MainActivity.lastTranscript = transcript;
      MainActivity.pendingTranscript = inserted ? null : transcript;
      if (!inserted) message("Transcript saved. Focus a text field, then hold Hex to paste it.");
    }
    if (hadTranscript && (watchNode != null || watchInputGen >= 0) && Prefs.trainingLogEnabled(this)) {
      startCorrectionWatch(
          watchNode,
          watchInputGen,
          transcriptionId,
          historyId,
          watchPkg,
          rawOriginal,
          transcript,
          watchPrefix,
          watchSuffix);
    } else if (watchNode != null) {
      watchNode.recycle();
    }
    reset(hadTranscript ? "done" : "✦");
  }

  private void startCorrectionWatch(
      AccessibilityNodeInfo node,
      long inputGen,
      String transcriptionId,
      long historyId,
      String appPackage,
      String rawOriginal,
      String insertedText,
      String prefix,
      String suffix) {
    finalizeCorrectionWatch();
    if (node != null && isBlockedNode(node)) {
      node.recycle();
      return;
    }
    watchedNode = node;
    watchedInputGeneration = inputGen;
    correctionSession =
        new CorrectionTracker.Session(
            transcriptionId,
            historyId,
            appPackage,
            rawOriginal,
            insertedText,
            prefix,
            suffix,
            SystemClock.elapsedRealtime());
    handler.postDelayed(correctionExpiry, CorrectionTracker.MAX_WATCH_MS);
    if (watchedInputGeneration >= 0) {
      handler.postDelayed(correctionPoll, 1500L);
    }
  }

  private void checkWatchedField() {
    if (correctionSession == null || correctionSession.isFinished()) return;
    long now = SystemClock.elapsedRealtime();
    String currentText = null;
    boolean fieldLost = false;

    if (watchedNode != null) {
      if (!watchedNode.refresh() || isBlockedNode(watchedNode)) {
        fieldLost = true;
      } else if (!watchedNode.isFocused()) {
        // Still read its final text before finalizing on focus loss.
        currentText = fieldText(watchedNode);
        fieldLost = true;
      } else {
        currentText = fieldText(watchedNode);
      }
    } else if (Build.VERSION.SDK_INT >= 33
        && watchedInputGeneration >= 0
        && getInputMethod() instanceof EditorInput input) {
      currentText = input.readTextForGeneration(watchedInputGeneration);
      if (currentText == null) {
        fieldLost = true;
      }
    } else {
      fieldLost = true;
    }

    if (currentText != null) {
      boolean hadCandidate = correctionSession.hasCandidate();
      CorrectionTracker.Correction immediate =
          correctionSession.observeFieldText(currentText, now);
      if (immediate != null) {
        emitCorrectionAndClear(immediate);
        return;
      }
      if (correctionSession.hasCandidate()) {
        handler.removeCallbacks(correctionSettle);
        handler.postDelayed(correctionSettle, CorrectionTracker.SETTLE_DELAY_MS);
      } else if (hadCandidate) {
        handler.removeCallbacks(correctionSettle);
      }
    }

    if (fieldLost) {
      finalizeCorrectionWatch();
    }
  }

  private void finalizeCorrectionWatch() {
    handler.removeCallbacks(correctionSettle);
    handler.removeCallbacks(correctionExpiry);
    handler.removeCallbacks(correctionPoll);
    if (correctionSession != null) {
      CorrectionTracker.Correction corr =
          correctionSession.finish(SystemClock.elapsedRealtime());
      correctionSession = null;
      if (corr != null) {
        TrainingLogger.logCorrection(
            this,
            corr.transcriptionId(),
            corr.historyId(),
            corr.appPackage(),
            "auto_edit",
            corr.rawText(),
            corr.insertedText(),
            corr.correctedText(),
            corr.before(),
            corr.after(),
            corr.editDelayMs(),
            corr.similarity());
      }
    }
    if (watchedNode != null) {
      watchedNode.recycle();
      watchedNode = null;
    }
    watchedInputGeneration = -1L;
  }

  private void emitCorrectionAndClear(CorrectionTracker.Correction corr) {
    handler.removeCallbacks(correctionSettle);
    handler.removeCallbacks(correctionExpiry);
    handler.removeCallbacks(correctionPoll);
    correctionSession = null;
    if (watchedNode != null) {
      watchedNode.recycle();
      watchedNode = null;
    }
    watchedInputGeneration = -1L;
    TrainingLogger.logCorrection(
        this,
        corr.transcriptionId(),
        corr.historyId(),
        corr.appPackage(),
        "auto_edit",
        corr.rawText(),
        corr.insertedText(),
        corr.correctedText(),
        corr.before(),
        corr.after(),
        corr.editDelayMs(),
        corr.similarity());
  }

  enum Insertion {
    CONFIRMED,
    ACCEPTED,
    REJECTED
  }

  private static boolean validSelection(String text, int from, int to) {
    return from >= 0 && to >= 0 && from <= text.length() && to <= text.length();
  }

  private Insertion insertWithInput(
      AccessibilityNodeInfo node, EditorInput.Snapshot snapshot, String transcript) {
    if (Build.VERSION.SDK_INT < 33 || !(getInputMethod() instanceof EditorInput input))
      return Insertion.REJECTED;
    return input.insert(node, node == null ? foregroundAppPackage() : null, snapshot, transcript);
  }

  private Insertion insertAtCursor(AccessibilityNodeInfo node, String transcript) {
    String before = fieldText(node);
    int from = selection(node, true), to = selection(node, false);
    if (!validSelection(before, from, to))
      return insertWithInput(node, captureInput(node), transcript);
    return insertAtSelection(node, from, to, transcript);
  }

  private Insertion insertAtSelection(AccessibilityNodeInfo node, int from, int to, String transcript) {
    String before = fieldText(node);
    TextInsertion.Result edit = TextInsertion.insert(before, from, to, transcript);
    Bundle args = new Bundle();
    args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, edit.text());
    if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return Insertion.REJECTED;
    // Some web editors acknowledge the action without changing their text. Never paste a
    // second time automatically after an accepted action: it may still be applied asynchronously.
    if (!node.refresh() || !Objects.equals(edit.text(), fieldText(node))) return Insertion.ACCEPTED;
    Bundle cursor = new Bundle();
    cursor.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, edit.cursor());
    cursor.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, edit.cursor());
    node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, cursor);
    return Insertion.CONFIRMED;
  }

  void retryTranscript() {
    if (busy || getSystemService(KeyguardManager.class).isKeyguardLocked()) return;
    String text = MainActivity.recoveryTranscript();
    if (text == null || text.isBlank()) {
      message("No transcript to paste yet. Tap Hex to dictate.");
      return;
    }
    AccessibilityNodeInfo current = focused();
    try {
      if (eligible(current)) {
        Insertion result = insertAtCursor(current, text);
        if (result == Insertion.CONFIRMED) {
          MainActivity.pendingTranscript = null;
          message("Transcript pasted.");
        } else {
          // Clipboard use is limited to this explicit recovery gesture, never automatic dictation.
          MainActivity.copyTranscript(this, text);
          boolean pasted =
              result == Insertion.REJECTED
                  && current.performAction(AccessibilityNodeInfo.ACTION_PASTE);
          MainActivity.pendingTranscript = text;
          message(
              pasted
                  ? "Paste requested. Your transcript is also copied if needed."
                  : "Transcript copied. Use Paste in this field.");
        }
      } else if (!isBlockedNode(current) && hasEligibleInput()) {
        Insertion result = insertWithInput(null, captureInput(null), text);
        if (result == Insertion.CONFIRMED) {
          MainActivity.pendingTranscript = null;
          message("Transcript pasted.");
        } else {
          MainActivity.copyTranscript(this, text);
          MainActivity.pendingTranscript = text;
          message("Transcript copied. Use Paste in this field.");
        }
      } else {
        message("Focus a text field, then hold Hex to paste.");
        return;
      }
      refreshRecovery();
    } finally {
      if (current != null) current.recycle();
    }
  }

  void fail(String message) {
    fail(message, true);
  }

  void fail(String message, boolean allowRetry) {
    if (!allowRetry) clearRecording();
    message(message);
    reset("failed");
  }

  void cancel() {
    DictationService.cancelCapture();
    clearRecording();
    reset("✦");
  }

  private void reset(String endState) {
    busy = false;
    starting = false;
    clearTarget();
    state(endState);
    scheduleRefresh();
  }

  private void clearTarget() {
    if (target != null) target.recycle();
    target = null;
    original = null;
    inputSnapshot = null;
  }

  private void message(String text) {
    Toast.makeText(this, text, Toast.LENGTH_LONG).show();
  }

  private void hide() {
    clearHold();
    if (settleCollapse != null) {
      handler.removeCallbacks(settleCollapse);
      settleCollapse = null;
    }
    if (bubble != null) {
      wm.removeView(overlay);
      bubble = null;
      retry = null;
      overlay = null;
    }
  }

  boolean isBubbleVisible() {
    return bubble != null;
  }

  @Override
  public void onInterrupt() {
    finalizeCorrectionWatch();
    cancel();
    hide();
  }

  @Override
  public void onDestroy() {
    finalizeCorrectionWatch();
    Prefs.get(this).unregisterOnSharedPreferenceChangeListener(appearanceListener);
    unregisterReceiver(screenOff);
    refreshScheduler.clear();
    handler.removeCallbacksAndMessages(null);
    DictationService.cancelCapture();
    clearRecording();
    clearTarget();
    hide();
    instance = null;
    super.onDestroy();
  }
}
