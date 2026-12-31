package dev.nosa.hex;

import static org.junit.Assert.*;

import org.junit.Test;

public class CorrectionTrackerTest {
  @Test
  public void capturesWordFixAndSettlesAfterEditing() {
    CorrectionTracker.Session session =
        new CorrectionTracker.Session(
            "tid-123",
            7L,
            "com.whatsapp",
            "we should test the coin model",
            "We should test the coin model.",
            "",
            "",
            1000L);

    // Intermediate backspace state.
    assertNull(session.observeFieldText("We should test the  model.", 2000L));
    // User types the corrected word.
    assertNull(session.observeFieldText("We should test the Qwen model.", 3200L));

    CorrectionTracker.Correction corr = session.finish(8000L);
    assertNotNull(corr);
    assertEquals("tid-123", corr.transcriptionId());
    assertEquals("We should test the coin model.", corr.insertedText());
    assertEquals("We should test the Qwen model.", corr.correctedText());
    assertEquals(2200L, corr.editDelayMs());
    assertTrue(corr.similarity() > 0.6);
  }

  @Test
  public void capturesEditWhenUserImmediatelySendsMessage() {
    CorrectionTracker.Session session =
        new CorrectionTracker.Session(
            "tid-456",
            8L,
            "com.whatsapp",
            "check cool app later",
            "Check cool app later.",
            "",
            "",
            1000L);

    assertNull(session.observeFieldText("Check Google Colab later.", 2500L));
    // Tapping Send clears the text field to empty string -> emits immediately.
    CorrectionTracker.Correction corr = session.observeFieldText("", 3000L);
    assertNotNull(corr);
    assertEquals("Check Google Colab later.", corr.correctedText());
    assertTrue(session.isFinished());
    assertNull(session.finish(5000L));
  }

  @Test
  public void isolatesMidSentenceSpliceEditsUsingPrefixAndSuffix() {
    CorrectionTracker.Session session =
        new CorrectionTracker.Session(
            "tid-789",
            9L,
            "com.slack",
            "with the orange stripes",
            "with the orange stripes",
            "The cat ",
            " jumped over the fence.",
            1000L);

    assertNull(
        session.observeFieldText(
            "The cat with the golden stripes jumped over the fence.", 2400L));
    CorrectionTracker.Correction corr = session.finish(7000L);
    assertNotNull(corr);
    assertEquals("with the orange stripes", corr.insertedText());
    assertEquals("with the golden stripes", corr.correctedText());
    assertEquals("The cat ", corr.before());
    assertEquals(" jumped over the fence.", corr.after());
  }

  @Test
  public void ignoresPureContinuationTypingAfterDictation() {
    CorrectionTracker.Session session =
        new CorrectionTracker.Session(
            "tid-10",
            10L,
            "com.whatsapp",
            "sounds good",
            "Sounds good.",
            "",
            "",
            1000L);

    assertNull(session.observeFieldText("Sounds good. See you at 5!", 2500L));
    assertNull(session.finish(7000L));
  }

  @Test
  public void capturesPunctuationCorrection() {
    CorrectionTracker.Session session =
        new CorrectionTracker.Session(
            "tid-11",
            11L,
            "com.whatsapp",
            "are you coming tonight",
            "Are you coming tonight.",
            "",
            "",
            1000L);

    assertNull(session.observeFieldText("Are you coming tonight?", 2200L));
    CorrectionTracker.Correction corr = session.finish(7000L);
    assertNotNull(corr);
    assertEquals("Are you coming tonight?", corr.correctedText());
  }

  @Test
  public void ignoresUnrelatedReplacement() {
    CorrectionTracker.Session session =
        new CorrectionTracker.Session(
            "tid-12",
            12L,
            "com.chrome",
            "let us deploy the server update after lunch tomorrow",
            "Let's deploy the server update after lunch tomorrow.",
            "",
            "",
            1000L);

    assertNull(
        session.observeFieldText(
            "https://example.com/completely/unrelated/pasted/link/with/tokens", 2000L));
    assertNull(session.finish(7000L));
  }
}
