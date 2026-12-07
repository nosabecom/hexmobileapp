package dev.nosa.hex;

import static org.junit.Assert.*;

import android.text.InputType;
import org.junit.Test;

public class EditorFocusTest {
  @Test
  public void refreshSchedulerNeverStarvesUnderContinuousEventFlood() {
    var scheduler = new EditorFocus.RefreshScheduler(120, 240);
    assertEquals(120, scheduler.schedule(0));
    assertEquals(120, scheduler.schedule(50));
    assertEquals(120, scheduler.schedule(100));
    assertEquals(90, scheduler.schedule(150));
    assertEquals(-1, scheduler.schedule(200));
    assertEquals(-1, scheduler.schedule(239));
    assertEquals(-1, scheduler.schedule(240));

    scheduler.markFired();
    assertEquals(120, scheduler.schedule(250));
  }

  @Test
  public void refreshSchedulerCoalescesShortBurstsAndResetsAfterClear() {
    var scheduler = new EditorFocus.RefreshScheduler(120, 240);
    assertEquals(120, scheduler.schedule(1000));
    assertEquals(120, scheduler.schedule(1040));
    scheduler.clear();
    assertEquals(120, scheduler.schedule(1050));
  }

  @Test
  public void passwordInputTypesAreExcludedWithOrWithoutFlags() {
    assertTrue(
        EditorFocus.isPasswordInputType(
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD));
    assertTrue(
        EditorFocus.isPasswordInputType(
            InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
    assertTrue(
        EditorFocus.isPasswordInputType(
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD));
    assertTrue(
        EditorFocus.isPasswordInputType(
            InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD));

    assertFalse(
        EditorFocus.isPasswordInputType(
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE));
    assertFalse(EditorFocus.isPasswordInputType(InputType.TYPE_CLASS_NUMBER));
    assertFalse(EditorFocus.isPasswordInputType(InputType.TYPE_NULL));
  }

  @Test
  public void editableInputTypesRejectNullAndPasswords() {
    assertFalse(EditorFocus.isEditableInputType(InputType.TYPE_NULL));
    assertFalse(
        EditorFocus.isEditableInputType(
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD));
    assertFalse(
        EditorFocus.isEditableInputType(
            InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD));
    assertTrue(
        EditorFocus.isEditableInputType(
            InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE));
    assertTrue(EditorFocus.isEditableInputType(InputType.TYPE_CLASS_NUMBER));
    assertTrue(EditorFocus.isEditableInputType(InputType.TYPE_CLASS_PHONE));
    assertTrue(EditorFocus.isEditableInputType(InputType.TYPE_CLASS_DATETIME));
  }

  @Test
  public void eligibleInputEnforcesPackageForegroundAndTypeSafety() {
    int textType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE;
    assertTrue(EditorFocus.isEligibleInput("com.twitter.android", textType, "com.twitter.android"));
    assertTrue(EditorFocus.isEligibleInput("com.twitter.android", textType, null));
    assertFalse(
        EditorFocus.isEligibleInput(
            "com.twitter.android", textType, "com.sec.android.app.launcher"));
    assertFalse(EditorFocus.isEligibleInput("com.twitter.android", textType, "dev.nosa.hex"));
    assertFalse(EditorFocus.isEligibleInput("dev.nosa.hex", textType, "dev.nosa.hex"));
    assertFalse(EditorFocus.isEligibleInput("dev.nosa.hex", textType, null));
    assertFalse(EditorFocus.isEligibleInput("", textType, null));
    assertFalse(EditorFocus.isEligibleInput(null, textType, null));
    assertFalse(
        EditorFocus.isEligibleInput(
            "com.twitter.android", InputType.TYPE_NULL, "com.twitter.android"));
    assertFalse(
        EditorFocus.isEligibleInput(
            "com.twitter.android",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD,
            "com.twitter.android"));
  }
}
