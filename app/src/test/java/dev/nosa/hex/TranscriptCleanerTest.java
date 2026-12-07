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
}
