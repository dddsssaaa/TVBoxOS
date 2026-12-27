package haier.routes;

import static org.junit.Assert.*;

import org.junit.Test;

public class RecoveryTest {
  private final Recovery clock = new Recovery();

  private void playing(long pos) {
    clock.start(0);
    assertFalse(clock.sample(1000, pos - 1000, 8505000));
    assertTrue(clock.sample(2000, pos, 8505000));
  }

  @Test
  public void failedShortSeekRetriesAndSwitchesAtUserTarget() {
    playing(6971840);
    clock.seek(7001840, 6971840, 3000);
    assertFalse(clock.sample(4000, 6972840, 8399760));
    assertFalse(clock.sample(5000, 6973840, 8399760));
    assertTrue(clock.interrupt());
    assertEquals(7001840, clock.target);
    clock.start(6000);
    assertFalse(clock.interrupt());
    assertEquals(7001840, clock.target);
    clock.start(7000);
    assertFalse(clock.sample(8000, 7000000, 8399760));
    assertTrue(clock.sample(9000, 7001000, 8399760));
    assertEquals(0, clock.target);
    assertEquals(7001000, clock.position);
  }

  @Test
  public void rewindAndSecondSeekIgnoreOldSamples() {
    playing(60000);
    clock.seek(70000, 60000, 3000);
    clock.seek(40000, 60000, 3500);
    clock.sample(4100, 61000, 120000);
    clock.sample(5100, 62000, 120000);
    assertEquals(40000, clock.position);
    assertFalse(clock.expired(27499));
    assertTrue(clock.expired(27500));
    assertTrue(clock.interrupt());
    assertEquals(40000, clock.target);
  }

  @Test
  public void restartedSeekKeepsMappedTargetUntilProgress() {
    playing(10000);
    clock.seek(115000, 10000, 2200);
    clock.start(3000);
    clock.translate(102000);
    assertFalse(clock.interrupt());
    assertEquals(102000, clock.target);
    assertEquals(102000, clock.position);
  }

  @Test
  public void prematureEndRetriesNearLastMovingFrame() {
    playing(4073400);
    assertTrue(clock.earlyEnd());
    assertTrue(clock.interrupt());
    assertEquals(4070400, clock.target);
  }

  @Test
  public void seekToFinalFrameDoesNotRestart() {
    playing(8475000);
    clock.seek(8505000, 8475000, 3000);
    assertFalse(clock.earlyEnd());
  }

  @Test
  public void realEndIsNotRetried() {
    playing(8503000);
    assertFalse(clock.earlyEnd());
  }

  @Test
  public void failedRetryRetainsTimeAcrossSources() {
    playing(4073400);
    assertTrue(clock.interrupt());
    clock.start(0);
    assertFalse(clock.sample(1000, 0, 0));
    assertFalse(clock.sample(2000, 1000, 8500000));
    assertFalse(clock.interrupt());
    assertEquals(4070400, clock.target);
    playing(4075000);
    assertFalse(clock.interrupt());
  }

  @Test
  public void stalledPlaybackAndStartupUseSeparateTimeouts() {
    clock.start(500);
    assertFalse(clock.expired(45499));
    assertTrue(clock.expired(45500));
    playing(50000);
    assertFalse(clock.sample(23000, 50000, 8505000));
    assertFalse(clock.expired(25999));
    assertTrue(clock.expired(26000));
  }

  @Test
  public void stablePlaybackRearmsRetry() {
    playing(4073400);
    assertTrue(clock.interrupt());
    playing(4075000);
    clock.sample(33000, 4106000, 8500000);
    assertTrue(clock.interrupt());
  }

  @Test
  public void transientResetNeverErasesProgress() {
    playing(4073400);
    clock.sample(3000, 0, 0);
    assertEquals(4073400, clock.position);
    assertTrue(clock.earlyEnd());
  }

  @Test
  public void startupFailureHasNoLocalRetry() {
    clock.start(0);
    assertFalse(clock.interrupt());
    assertFalse(clock.earlyEnd());
    clock.restore(765000);
    assertTrue(clock.earlyEnd());
    assertFalse(clock.interrupt());
    assertEquals(762000, clock.target);
  }

  @Test
  public void shortClipDoesNotReplayFinalSeconds() {
    clock.start(0);
    clock.sample(500, 16000, 20000);
    clock.sample(1500, 17800, 20000);
    assertFalse(clock.earlyEnd());
  }

  @Test
  public void timelineChangeDoesNotRearmAnExistingRetry() {
    playing(4073400);
    assertTrue(clock.interrupt());
    clock.translate(4035400);
    assertEquals(4038400, clock.position);
    playing(4038000);
    assertFalse(clock.interrupt());
  }
}
