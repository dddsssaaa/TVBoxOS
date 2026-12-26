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
  public void prematureEndRetriesNearLastMovingFrame() {
    playing(4073400);
    assertTrue(clock.earlyEnd());
    assertTrue(clock.interrupt());
    assertEquals(4070400, clock.target);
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
