package dev.nosa.hex;

import static org.junit.Assert.*;

import org.junit.Test;

public class TranscriptCleanerTest {
  @Test
  public void removesVerbalFillersAndFixesCapitalization() {
    assertEquals("The build passed.", TranscriptCleaner.clean("Um, uh, the build passed."));
    assertEquals("I think so.", TranscriptCleaner.clean("I, um, uh, think so."));
    assertEquals("I think so.", TranscriptCleaner.clean("I think so, um."));
    assertEquals("Okay. Let us go.", TranscriptCleaner.clean("Okay. Um, let us go."));
    assertEquals("I wanted to go.", TranscriptCleaner.clean("I, like, wanted to go."));
    assertEquals("It worked.", TranscriptCleaner.clean("You know, it worked."));
    assertEquals("", TranscriptCleaner.clean("Um, uh."));
  }

  @Test
  public void preservesMeaningfulUsesOfDiscourseWords() {
    assertEquals("I like pizza and I mean it.", TranscriptCleaner.clean("I like pizza and I mean it."));
    assertEquals("It looks like rain.", TranscriptCleaner.clean("It looks like rain."));
  }

  @Test
  public void collapsesStuttersWhileKeepingIntentionalDoubleWords() {
    assertEquals(
        "I want to go to the store.",
        TranscriptCleaner.clean("I I want to go to the the store."));
    assertEquals(
        "We should check this.",
        TranscriptCleaner.clean("We should, we should check this."));
    assertEquals(
        "I had had enough and it was very very good.",
        TranscriptCleaner.clean("I had had enough and it was very very good."));
    assertEquals("Bye bye, no no.", TranscriptCleaner.clean("Bye bye, no no."));
  }

  @Test
  public void fixesSpacingPronounIAndPreservesTechnicalTokens() {
    assertEquals("Retried words", TranscriptCleaner.clean("Retried words"));
    assertEquals(
        "I think I'm ready. Check 0.2.2 at 3:30 in hex_server.py.",
        TranscriptCleaner.clean("i think i'm ready .  check 0.2.2 at 3:30 in hex_server.py ."));
    assertEquals("Wait... what?", TranscriptCleaner.clean("Wait... what?"));
  }

  @Test
  public void preservesNewEraCommandPrefixes() {
    assertEquals("Insert, hello world.", TranscriptCleaner.clean("Insert, um, hello world."));
    assertEquals("Literal no sir.", TranscriptCleaner.clean("Literal no sir."));
  }

  @Test
  public void fitsTextToSurroundingCursorContext() {
    assertEquals(
        "from Harvard",
        TranscriptCleaner.fitToContext(
            "from Harvard.", "Little Pump ", "has blessed the timeline."));
    assertEquals(
        "at 3:30 PM",
        TranscriptCleaner.fitToContext("at 3:30 PM.", "Let's meet tomorrow", "."));
    assertEquals(
        "on",
        TranscriptCleaner.fitToContext("on.", "We met ", "Tuesday at 3 PM."));
    assertEquals(
        "Middle sentence.",
        TranscriptCleaner.fitToContext("middle sentence.", "First sentence. ", "Second sentence."));
    assertEquals(
        "Honestly,",
        TranscriptCleaner.fitToContext("honestly.", "", "we should ship it."));
    assertEquals(
        "Around 3:30 works.",
        TranscriptCleaner.fitToContext("around 3:30 works.", "Let's meet tomorrow. ", ""));
    assertEquals(
        "with the orange stripes",
        TranscriptCleaner.fitToContext(
            "With the orange stripes.", "The cat ", "jumped over the fence."));
    assertEquals(
        "the new model",
        TranscriptCleaner.fitToContext("The new model.", "I want to test ", "on my phone."));
    assertEquals(
        "Nosa and Marcus",
        TranscriptCleaner.fitToContext("Nosa and Marcus.", "Can you ask ", "to review the PR?"));
    assertEquals(
        "API and JSON",
        TranscriptCleaner.fitToContext("API and JSON.", "Check the ", "settings."));
    assertEquals(
        "I",
        TranscriptCleaner.fitToContext("I.", "I think ", "already fixed that."));
  }

  @Test
  public void appliesCleanBoundarySpacingWithoutBreakingExistingTestsOrPunctuation() {
    assertEquals("Retried words", TranscriptCleaner.applyBoundarySpacing("Retried words", "Hello ", ""));
    assertEquals(
        " from Harvard",
        TranscriptCleaner.applyBoundarySpacing("from Harvard", "Little Pump", " has blessed."));
    assertEquals(
        "from Harvard ",
        TranscriptCleaner.applyBoundarySpacing("from Harvard", "Little Pump ", "has blessed."));
    assertEquals(
        ", a scholar,",
        TranscriptCleaner.applyBoundarySpacing(", a scholar,", "Little Pump", " has blessed."));
    assertEquals(
        " Around 3.",
        TranscriptCleaner.applyBoundarySpacing("Around 3.", "Let's meet tomorrow.", ""));
    assertEquals("test", TranscriptCleaner.applyBoundarySpacing("test", "(", ")"));
  }

  @Test
  public void formatsCleanupFallbackNotesWithRealReasons() {
    assertNull(TranscriptCleaner.formatFallbackNote(null, false));
    assertNull(TranscriptCleaner.formatFallbackNote("   ", false));
    assertEquals(
        "AI cleanup failed (ollama timed out); used basic cleanup.",
        TranscriptCleaner.formatFallbackNote("ollama timed out", false));
    assertEquals(
        "AI cleanup failed (Cleanup dropped too many words); used basic cleanup.",
        TranscriptCleaner.formatFallbackNote("Cleanup dropped\n  too many words", false));
    assertEquals(
        "Partial AI cleanup (3/4 parts cleaned; ollama timed out)",
        TranscriptCleaner.formatFallbackNote(
            "Partial AI cleanup (3/4 parts cleaned; ollama timed out)", true));
    assertEquals(
        "Partial AI cleanup (1 chunk timed out).",
        TranscriptCleaner.formatFallbackNote("1 chunk timed out", true));
    String veryLong = "x".repeat(200);
    String formatted = TranscriptCleaner.formatFallbackNote(veryLong, false);
    assertTrue(formatted.contains("…"));
    assertTrue(formatted.length() < 180);
  }
}
