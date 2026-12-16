package dev.nosa.hex;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Fast, offline deterministic cleanup for verbal fillers, stutters, and spacing. */
final class TranscriptCleaner {
  private static final String FILLER_ALT = "ummm|uhhh|umm|uhh|erm|ahh|hmm|um|uh|er|ah|hm";

  private static final Set<String> ALLOWED_DOUBLES =
      Set.of(
          "had", "that", "is", "was", "very", "really", "so", "no", "yes", "bye",
          "ha", "he", "blah", "tsk", "night", "more", "much", "far", "long", "way",
          "on", "up", "out", "in", "all", "ever", "never", "do", "can", "will");

  private static final Set<String> MID_SENTENCE_LOWER_STARTERS =
      Set.of(
          "a", "about", "actually", "after", "all", "already", "also", "although", "an", "and",
          "any", "anyway", "are", "around", "as", "at", "basically", "be", "because", "been",
          "before", "between", "both", "but", "by", "can", "could", "did", "do", "does", "during",
          "each", "either", "even", "every", "for", "from", "had", "has", "have", "he", "he's",
          "her", "here", "his", "honestly", "how", "if", "in", "into", "is", "it", "it's", "its",
          "just", "like", "many", "maybe", "might", "more", "most", "much", "must", "my", "neither",
          "no", "not", "now", "of", "on", "only", "or", "our", "out", "over", "probably", "really",
          "she", "she's", "should", "since", "so", "some", "still", "than", "that", "that's", "the",
          "their", "them", "then", "there", "there's", "these", "they", "they're", "this", "those",
          "though", "through", "to", "under", "unless", "until", "up", "very", "was", "we", "we're",
          "well", "were", "what", "when", "where", "whether", "which", "while", "who", "why", "will",
          "with", "without", "would", "yes", "yet", "you", "you're", "your");

  private static final Pattern MID_SENTENCE_STARTER =
      Pattern.compile("^(\\s*)([A-Z][a-z']+)(?=\\s|[,.;:!?)]|$)");

  private static final Pattern PREFIX =
      Pattern.compile("^((?:insert|literal)\\s*,?\\s+)(.*)$", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
  private static final Pattern LEADING_DISCOURSE =
      Pattern.compile("^(?:you know|i mean|like),\\s+(?=\\S)", Pattern.CASE_INSENSITIVE);
  private static final Pattern MID_DISCOURSE =
      Pattern.compile(",\\s+(?:you know|i mean|like),\\s+(?=\\S)", Pattern.CASE_INSENSITIVE);
  private static final Pattern LEADING_FILLER =
      Pattern.compile("^(?:(?:" + FILLER_ALT + ")(?:[,.;:!?…]*(?:\\s+|$)|-+(?:\\s+|$)))+", Pattern.CASE_INSENSITIVE);
  private static final Pattern TRAILING_FILLER =
      Pattern.compile("(?:,\\s*|\\s+)(?:" + FILLER_ALT + ")(?=\\s*[.!?;:]?\\s*$)", Pattern.CASE_INSENSITIVE);
  private static final Pattern COMMA_MID_FILLER =
      Pattern.compile(",\\s+(?:(?:" + FILLER_ALT + ")(?:,\\s*|\\s+))+", Pattern.CASE_INSENSITIVE);
  private static final Pattern MID_FILLER =
      Pattern.compile("(?<=[\\s(])(?:" + FILLER_ALT + ")(?:,\\s*|\\s+)", Pattern.CASE_INSENSITIVE);
  private static final Pattern POST_SENTENCE_FILLER =
      Pattern.compile("([.!?])\\s+(?:(?:" + FILLER_ALT + ")[,.;:!?-]*\\s+)+([a-zA-Z])", Pattern.CASE_INSENSITIVE);
  private static final Pattern PHRASE_STUTTER =
      Pattern.compile("\\b([A-Za-z']+(?:\\s+[A-Za-z']+){1,2})(?:[,\\s—–-]+)\\1\\b", Pattern.CASE_INSENSITIVE);
  private static final Pattern WORD_STUTTER =
      Pattern.compile("\\b([A-Za-z']+)(?:,\\s+|\\s+[—–-]\\s*|[—–-]|\\s+)\\1\\b", Pattern.CASE_INSENSITIVE);
  private static final Pattern MULTI_SPACE = Pattern.compile("[ \\t]{2,}");
  private static final Pattern SPACE_BEFORE_PUNCT = Pattern.compile("[ \\t]+([,.;:!?])");
  private static final Pattern MULTI_COMMA = Pattern.compile(",{2,}");
  private static final Pattern DOUBLE_DOT = Pattern.compile("(?<!\\.)\\.\\.(?!\\.)");
  private static final Pattern LEADING_PUNCT = Pattern.compile("^[,;:\\s]+");
  private static final Pattern COMMA_BEFORE_END = Pattern.compile(",\\s*([.!?])");
  private static final Pattern STANDALONE_I =
      Pattern.compile("(?<![.\\w/])i(?=(?:'(?:m|ve|ll|d))?\\b)");
  private static final Pattern SENTENCE_CAP = Pattern.compile("(?<!\\.\\.)([.!?]\\s+)([a-z])");

  private TranscriptCleaner() {}

  static String clean(String text) {
    if (text == null || text.isBlank()) return "";
    String trimmed = text.trim();
    String prefix = "";
    String body = trimmed;
    Matcher prefixMatch = PREFIX.matcher(trimmed);
    if (prefixMatch.matches()) {
      prefix = prefixMatch.group(1);
      body = prefixMatch.group(2);
      if (body.isEmpty()) return trimmed;
    }

    boolean hadUpperStart = false;
    Matcher leadDiscourse = LEADING_DISCOURSE.matcher(body);
    if (leadDiscourse.find()) {
      hadUpperStart = hasUpper(leadDiscourse.group());
      body = body.substring(leadDiscourse.end());
    }
    body = MID_DISCOURSE.matcher(body).replaceAll(" ");

    Matcher leadFiller = LEADING_FILLER.matcher(body);
    if (leadFiller.find()) {
      hadUpperStart = hadUpperStart || hasUpper(leadFiller.group());
      body = body.substring(leadFiller.end());
      if (hadUpperStart && !body.isEmpty()) body = capitalizeFirstLetter(body);
    }

    body = TRAILING_FILLER.matcher(body).replaceAll("");
    body = COMMA_MID_FILLER.matcher(body).replaceAll(" ");
    body = MID_FILLER.matcher(body).replaceAll("");
    body = replacePostSentenceFiller(body);

    for (int i = 0; i < 2; i++) {
      body = PHRASE_STUTTER.matcher(body).replaceAll("$1");
    }
    for (int i = 0; i < 3; i++) {
      String updated = dedupWords(body);
      if (updated.equals(body)) break;
      body = updated;
    }

    body = MULTI_SPACE.matcher(body).replaceAll(" ");
    body = SPACE_BEFORE_PUNCT.matcher(body).replaceAll("$1");
    body = MULTI_COMMA.matcher(body).replaceAll(",");
    body = DOUBLE_DOT.matcher(body).replaceAll(".");
    body = LEADING_PUNCT.matcher(body).replaceAll("");
    body = COMMA_BEFORE_END.matcher(body).replaceAll("$1");
    body = STANDALONE_I.matcher(body).replaceAll("I");
    body = capitalizeAfterSentence(body);
    body = body.trim();

    if (body.isEmpty()) return "";
    if (hadUpperStart) body = capitalizeFirstLetter(body);
    return (prefix + body).trim();
  }

  /** Adjust boundary punctuation and capitalization for mid-sentence splicing. */
  static String fitToContext(String text, String before, String after) {
    if (text == null || text.isBlank()) return "";
    String cleaned = text.trim();
    String bRaw = before == null ? "" : before;
    String aRaw = after == null ? "" : after;
    String beforeTrimmed = stripTrailingWhitespace(bRaw);
    String afterTrimmed = stripLeadingWhitespace(aRaw);
    boolean beforeEndsSentence =
        beforeTrimmed.isEmpty()
            || ".!?".indexOf(beforeTrimmed.charAt(beforeTrimmed.length() - 1)) >= 0
            || bRaw.endsWith("\n");

    if (!afterTrimmed.isEmpty()) {
      char next = afterTrimmed.charAt(0);
      if (".,!?;:".indexOf(next) >= 0) {
        if (!cleaned.endsWith("...")) {
          while (!cleaned.isEmpty() && ".,!?;:".indexOf(cleaned.charAt(cleaned.length() - 1)) >= 0) {
            cleaned = cleaned.substring(0, cleaned.length() - 1).trim();
          }
        }
      } else if (beforeTrimmed.isEmpty() && (Character.isLowerCase(next) || Character.isDigit(next))) {
        cleaned = capitalizeFirstLetter(cleaned);
        if (cleaned.endsWith(".") && !cleaned.endsWith("...")) {
          String withoutDot = cleaned.substring(0, cleaned.length() - 1).trim();
          int words = withoutDot.isEmpty() ? 0 : withoutDot.split("\\s+").length;
          cleaned = (words >= 1 && words <= 3) ? withoutDot + "," : withoutDot;
        }
      } else if (Character.isLowerCase(next)
          || Character.isDigit(next)
          || (!beforeEndsSentence && Character.isLetterOrDigit(next))) {
        if (cleaned.endsWith(".") && !cleaned.endsWith("...")) {
          cleaned = cleaned.substring(0, cleaned.length() - 1).trim();
        }
      }
    }

    if (beforeEndsSentence) {
      cleaned = capitalizeFirstLetter(cleaned);
    } else if (":\"'“‘([{".indexOf(beforeTrimmed.charAt(beforeTrimmed.length() - 1)) < 0) {
      cleaned = lowercaseMidSentenceStarter(cleaned);
    }
    return cleaned;
  }

  private static String lowercaseMidSentenceStarter(String text) {
    Matcher m = MID_SENTENCE_STARTER.matcher(text);
    if (!m.find()) return text;
    String word = m.group(2);
    if (!MID_SENTENCE_LOWER_STARTERS.contains(word.toLowerCase(Locale.ROOT))) return text;
    return m.group(1)
        + Character.toLowerCase(word.charAt(0))
        + word.substring(1)
        + text.substring(m.end());
  }

  /** Add clean leading/trailing spaces when splicing into existing text without breaking punctuation. */
  static String applyBoundarySpacing(String text, String before, String after) {
    if (text == null || text.isEmpty()) return "";
    String result = text;
    if (before != null && !before.isEmpty()) {
      char prev = before.charAt(before.length() - 1);
      char first = result.charAt(0);
      if (!Character.isWhitespace(prev)
          && "([{\"'/-—–".indexOf(prev) < 0
          && !Character.isWhitespace(first)
          && ".,!?;:)]}\"'".indexOf(first) < 0) {
        result = " " + result;
      }
    }
    if (after != null && !after.isEmpty()) {
      char next = after.charAt(0);
      char last = result.charAt(result.length() - 1);
      if (!Character.isWhitespace(next)
          && ".,!?;:)]}\"'".indexOf(next) < 0
          && !Character.isWhitespace(last)
          && "([{\"'/-—–".indexOf(last) < 0) {
        result = result + " ";
      }
    }
    return result;
  }

  private static String stripLeadingWhitespace(String s) {
    int i = 0;
    while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
    return s.substring(i);
  }

  private static String stripTrailingWhitespace(String s) {
    int i = s.length();
    while (i > 0 && Character.isWhitespace(s.charAt(i - 1))) i--;
    return s.substring(0, i);
  }

  private static boolean hasUpper(String s) {
    for (int i = 0; i < s.length(); i++) {
      if (Character.isUpperCase(s.charAt(i))) return true;
    }
    return false;
  }

  static String formatFallbackNote(String error, boolean usedAi) {
    if (error == null || error.isBlank()) return null;
    String concise = error.replaceAll("\\s+", " ").trim();
    if (concise.length() > 120) concise = concise.substring(0, 119) + "…";
    if (usedAi) {
      if (concise.toLowerCase(Locale.ROOT).startsWith("partial ai cleanup")) return concise;
      return "Partial AI cleanup (" + concise + ").";
    }
    return "AI cleanup failed (" + concise + "); used basic cleanup.";
  }

  private static String capitalizeFirstLetter(String text) {
    for (int i = 0; i < text.length(); ) {
      int code = text.codePointAt(i);
      int count = Character.charCount(code);
      if (Character.isLetter(code)) {
        String first = new String(Character.toChars(code)).toUpperCase(Locale.ROOT);
        return text.substring(0, i) + first + text.substring(i + count);
      }
      if (!Character.isWhitespace(code)) return text;
      i += count;
    }
    return text;
  }

  private static String replacePostSentenceFiller(String body) {
    Matcher m = POST_SENTENCE_FILLER.matcher(body);
    StringBuffer out = new StringBuffer();
    while (m.find()) {
      m.appendReplacement(
          out, Matcher.quoteReplacement(m.group(1) + " " + m.group(2).toUpperCase(Locale.ROOT)));
    }
    m.appendTail(out);
    return out.toString();
  }

  private static String dedupWords(String body) {
    Matcher m = WORD_STUTTER.matcher(body);
    StringBuffer out = new StringBuffer();
    while (m.find()) {
      String word = m.group(1);
      String replacement =
          ALLOWED_DOUBLES.contains(word.toLowerCase(Locale.ROOT)) ? m.group(0) : word;
      m.appendReplacement(out, Matcher.quoteReplacement(replacement));
    }
    m.appendTail(out);
    return out.toString();
  }

  private static String capitalizeAfterSentence(String body) {
    Matcher m = SENTENCE_CAP.matcher(body);
    StringBuffer out = new StringBuffer();
    while (m.find()) {
      m.appendReplacement(
          out, Matcher.quoteReplacement(m.group(1) + m.group(2).toUpperCase(Locale.ROOT)));
    }
    m.appendTail(out);
    return out.toString();
  }
}
