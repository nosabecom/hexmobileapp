package dev.nosa.hex;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Pure, framework-independent state machine that watches a text field right after Hex inserts a
 * transcript and isolates genuine user corrections (while ignoring pure continuation typing,
 * intermediate backspaces, or unrelated full-field replacements).
 */
final class CorrectionTracker {
  static final long SETTLE_DELAY_MS = 4500L;
  static final long MAX_WATCH_MS = 25000L;
  private static final double MIN_SIMILARITY = 0.25;

  record Correction(
      String transcriptionId,
      long historyId,
      String appPackage,
      String rawText,
      String insertedText,
      String correctedText,
      String before,
      String after,
      long editDelayMs,
      double similarity) {}

  static final class Session {
    final String transcriptionId;
    final long historyId;
    final String appPackage;
    final String rawText;
    final String insertedText;
    final String prefix;
    final String suffix;
    final String expectedField;
    final long insertedAtMs;

    private String lastObservedField;
    private String lastCandidate;
    private double lastSimilarity;
    private long lastEditAtMs;
    private boolean finished;

    Session(
        String transcriptionId,
        long historyId,
        String appPackage,
        String rawText,
        String insertedText,
        String prefix,
        String suffix,
        long insertedAtMs) {
      this.transcriptionId = transcriptionId == null ? "" : transcriptionId;
      this.historyId = historyId;
      this.appPackage = appPackage == null ? "" : appPackage;
      this.rawText = rawText == null ? "" : rawText;
      this.insertedText = insertedText == null ? "" : insertedText;
      this.prefix = prefix == null ? "" : prefix;
      this.suffix = suffix == null ? "" : suffix;
      this.expectedField = this.prefix + this.insertedText + this.suffix;
      this.insertedAtMs = insertedAtMs;
      this.lastObservedField = this.expectedField;
    }

    boolean isFinished() {
      return finished;
    }

    boolean hasCandidate() {
      return lastCandidate != null;
    }

    /**
     * Observe the current text of the watched field.
     *
     * @return a finalized {@link Correction} immediately if the field was cleared (e.g. user hit
     *     Send after editing), or {@code null} while still watching.
     */
    Correction observeFieldText(String currentField, long nowMs) {
      if (finished) return null;
      if (nowMs - insertedAtMs > MAX_WATCH_MS) {
        return finish(nowMs);
      }
      String current = currentField == null ? "" : currentField;
      if (current.equals(lastObservedField)) return null;
      lastObservedField = current;

      // Field was cleared (e.g. user tapped Send in WhatsApp/Messages): finalize any captured edit.
      if (current.trim().isEmpty()) {
        return finish(nowMs);
      }

      if (current.equals(expectedField)) {
        // User undid back to exact inserted text.
        lastCandidate = null;
        return null;
      }

      String span = extractEditedSpan(prefix, suffix, insertedText, current);
      if (span == null) return null;

      String insertedTrimmed = insertedText.trim();
      String candidateTrimmed = span.trim();
      if (candidateTrimmed.isEmpty() || candidateTrimmed.equals(insertedTrimmed)) {
        return null;
      }
      if (isPureContinuation(insertedTrimmed, candidateTrimmed)) {
        return null;
      }

      double sim = similarity(insertedTrimmed, candidateTrimmed);
      if (!isPlausibleCorrection(insertedTrimmed, candidateTrimmed, sim)) {
        return null;
      }

      lastCandidate = candidateTrimmed;
      lastSimilarity = sim;
      lastEditAtMs = nowMs;
      return null;
    }

    /** Finalize this watch (on settle timer, focus loss, screen off, or next dictation). */
    Correction finish(long nowMs) {
      if (finished) return null;
      finished = true;
      if (lastCandidate == null) return null;
      String insertedTrimmed = insertedText.trim();
      if (lastCandidate.equals(insertedTrimmed)) return null;
      long delay = Math.max(0L, (lastEditAtMs > 0 ? lastEditAtMs : nowMs) - insertedAtMs);
      String beforeCtx = prefix.length() > 160 ? prefix.substring(prefix.length() - 160) : prefix;
      String afterCtx = suffix.length() > 160 ? suffix.substring(0, 160) : suffix;
      return new Correction(
          transcriptionId,
          historyId,
          appPackage,
          rawText,
          insertedTrimmed,
          lastCandidate,
          beforeCtx,
          afterCtx,
          delay,
          Math.round(lastSimilarity * 1000.0) / 1000.0);
    }
  }

  static String extractEditedSpan(
      String prefix, String suffix, String insertedText, String currentField) {
    if (currentField == null || insertedText == null || insertedText.trim().isEmpty()) return null;

    int start = 0;
    if (!prefix.isEmpty()) {
      if (currentField.startsWith(prefix)) {
        start = prefix.length();
      } else {
        int common = commonPrefixLength(prefix, currentField);
        // Require most of prefix to match (or small edit right at the boundary).
        if (prefix.length() - common > 8 && common < prefix.length() * 0.7) {
          return null;
        }
        start = common;
      }
    }

    int end = currentField.length();
    if (!suffix.isEmpty()) {
      if (currentField.length() - start >= suffix.length() && currentField.endsWith(suffix)) {
        end = currentField.length() - suffix.length();
      } else {
        int common = commonSuffixLength(suffix, currentField.substring(start));
        if (suffix.length() - common > 8 && common < suffix.length() * 0.7) {
          return null;
        }
        end = currentField.length() - common;
      }
    }

    if (end <= start) return null;
    return currentField.substring(start, end);
  }

  /**
   * Returns true if the user merely kept typing additional words after the inserted transcript
   * without altering the dictated text itself.
   */
  static boolean isPureContinuation(String inserted, String candidate) {
    if (candidate.length() <= inserted.length()) return false;
    if (!candidate.startsWith(inserted)) return false;
    char next = candidate.charAt(inserted.length());
    // Adding trailing punctuation right onto an unpunctuated word is a punctuation correction,
    // not continuation, unless followed by whitespace + more text.
    if (Character.isWhitespace(next)) return true;
    String tail = candidate.substring(inserted.length());
    return tail.length() > 3 && tail.contains(" ");
  }

  static boolean isPlausibleCorrection(String inserted, String candidate, double sim) {
    if (inserted.isEmpty() || candidate.isEmpty()) return false;
    if (candidate.length() > 2000) return false;
    int lenDiff = Math.abs(candidate.length() - inserted.length());
    double ratio = (double) candidate.length() / Math.max(1, inserted.length());
    if (lenDiff > 60 && (ratio < 0.35 || ratio > 2.2)) return false;
    if (inserted.length() <= 16 && candidate.length() <= 24 && lenDiff <= 12) {
      // Short 1-2 word dictations ("coin" -> "Qwen", "no sir" -> "Nosa") can have lower char
      // overlap even when they are exact word fixes.
      return true;
    }
    return sim >= MIN_SIMILARITY;
  }

  /** Combined word-Jaccard + character-bigram Dice similarity in [0.0, 1.0]. */
  static double similarity(String a, String b) {
    String na = a.toLowerCase(Locale.ROOT).trim();
    String nb = b.toLowerCase(Locale.ROOT).trim();
    if (na.equals(nb)) return 1.0;
    if (na.isEmpty() || nb.isEmpty()) return 0.0;

    double bigram = dice(bigrams(na), bigrams(nb));
    double word = dice(words(na), words(nb));
    return Math.max(bigram, word * 0.85 + bigram * 0.15);
  }

  private static Set<String> bigrams(String s) {
    Set<String> set = new HashSet<>();
    if (s.length() < 2) {
      set.add(s);
      return set;
    }
    for (int i = 0; i < s.length() - 1; i++) {
      set.add(s.substring(i, i + 2));
    }
    return set;
  }

  private static Set<String> words(String s) {
    Set<String> set = new HashSet<>();
    for (String part : s.split("[^a-z0-9']+")) {
      if (!part.isEmpty()) set.add(part);
    }
    return set;
  }

  private static double dice(Set<String> a, Set<String> b) {
    if (a.isEmpty() && b.isEmpty()) return 1.0;
    if (a.isEmpty() || b.isEmpty()) return 0.0;
    int inter = 0;
    for (String item : a) {
      if (b.contains(item)) inter++;
    }
    return (2.0 * inter) / (a.size() + b.size());
  }

  private static int commonPrefixLength(String a, String b) {
    int n = Math.min(a.length(), b.length());
    int i = 0;
    while (i < n && a.charAt(i) == b.charAt(i)) i++;
    return i;
  }

  private static int commonSuffixLength(String a, String b) {
    int na = a.length();
    int nb = b.length();
    int n = Math.min(na, nb);
    int i = 0;
    while (i < n && a.charAt(na - 1 - i) == b.charAt(nb - 1 - i)) i++;
    return i;
  }
}
