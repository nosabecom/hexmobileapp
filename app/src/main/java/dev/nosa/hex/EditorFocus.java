package dev.nosa.hex;

import android.text.InputType;

/** Shared focus, input-type, and bounded refresh scheduling rules for the dictation bubble. */
final class EditorFocus {
  static final String SELF_PACKAGE = "dev.nosa.hex";
  static final long REFRESH_DEBOUNCE_MS = 120;
  static final long REFRESH_MAX_WAIT_MS = 240;

  static boolean isSelfPackage(CharSequence pkg) {
    return pkg != null && SELF_PACKAGE.contentEquals(pkg);
  }

  static boolean isPasswordInputType(int inputType) {
    int inputClass = inputType & InputType.TYPE_MASK_CLASS;
    int variation = inputType & InputType.TYPE_MASK_VARIATION;
    if (inputClass == InputType.TYPE_CLASS_TEXT) {
      return variation == InputType.TYPE_TEXT_VARIATION_PASSWORD
          || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
          || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD;
    }
    return inputClass == InputType.TYPE_CLASS_NUMBER
        && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD;
  }

  static boolean isEditableInputType(int inputType) {
    return (inputType & InputType.TYPE_MASK_CLASS) != 0 && !isPasswordInputType(inputType);
  }

  static boolean isEligibleInput(String inputPackage, int inputType, String foregroundPackage) {
    if (inputPackage == null || inputPackage.isEmpty() || isSelfPackage(inputPackage)) return false;
    if (!isEditableInputType(inputType)) return false;
    return foregroundPackage == null || foregroundPackage.equals(inputPackage);
  }

  /**
   * Coalesces bursts of accessibility events while guaranteeing a refresh runs within {@code
   * maxWaitMs}, preventing continuous content updates from starving focus detection.
   */
  static final class RefreshScheduler {
    private final long debounceMs;
    private final long maxWaitMs;
    private long pendingSince = -1;
    private long scheduledAt = -1;

    RefreshScheduler() {
      this(REFRESH_DEBOUNCE_MS, REFRESH_MAX_WAIT_MS);
    }

    RefreshScheduler(long debounceMs, long maxWaitMs) {
      this.debounceMs = debounceMs;
      this.maxWaitMs = Math.max(debounceMs, maxWaitMs);
    }

    /**
     * Returns the new delay in milliseconds to post, or {@code -1} if an existing pending callback
     * is already scheduled to fire at or before the max-wait deadline.
     */
    long schedule(long now) {
      if (pendingSince < 0) {
        pendingSince = now;
        scheduledAt = now + debounceMs;
        return debounceMs;
      }
      long deadline = pendingSince + maxWaitMs;
      long target = Math.min(now + debounceMs, deadline);
      if (target <= scheduledAt) return -1;
      scheduledAt = target;
      return Math.max(0, target - now);
    }

    void markFired() {
      clear();
    }

    void clear() {
      pendingSince = -1;
      scheduledAt = -1;
    }
  }
}
