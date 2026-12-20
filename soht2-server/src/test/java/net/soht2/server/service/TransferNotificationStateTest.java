/* SOHT2 © Licensed under MIT 2026. */
package net.soht2.server.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import lombok.val;
import org.junit.jupiter.api.Test;

class TransferNotificationStateTest {

  private static final long SECOND = Duration.ofSeconds(1).toNanos();
  private static final long T0 = 1_000_000_000_000L;

  private static TransferNotificationState opened() {
    val state = new TransferNotificationState();
    state.initialize(0, 0, T0);
    return state;
  }

  @Test
  void sample_uninitializedNeverSignals() {
    val state = new TransferNotificationState();
    assertThat(state.sample(1_000_000, 1_000_000, T0 + 10 * SECOND, SECOND)).isFalse();
  }

  @Test
  void sample_readOnlyChange() {
    assertThat(opened().sample(2048, 0, T0 + SECOND, SECOND)).isTrue();
  }

  @Test
  void sample_writeOnlyChange() {
    assertThat(opened().sample(0, 2048, T0 + SECOND, SECOND)).isTrue();
  }

  @Test
  void sample_bothDirectionsInOneSignal() {
    val state = opened();
    assertThat(state.sample(2048, 4096, T0 + SECOND, SECOND)).isTrue();
    assertThat(state.sample(2048, 4096, T0 + 3 * SECOND, SECOND)).isFalse();
  }

  @Test
  void sample_unchangedStaysQuiet() {
    val state = opened();
    for (int i = 1; i <= 5; i++) assertThat(state.sample(0, 0, T0 + i * SECOND, SECOND)).isFalse();
  }

  @Test
  void sample_rawChangeWithSameDisplayIsSuppressedWithoutAdvancingBaseline() {
    val state = new TransferNotificationState();
    state.initialize(1024, 0, T0);
    // 1029 still displays as "1 KiB"
    assertThat(state.sample(1029, 0, T0 + SECOND, SECOND)).isFalse();
    // the suppressed sample neither restarted the cooldown nor moved the baseline
    assertThat(state.sample(1030, 0, T0 + SECOND, SECOND)).isTrue();
  }

  @Test
  void sample_retainsLastSignaledBaseline() {
    val state = opened();
    assertThat(state.sample(1152, 0, T0 + SECOND, SECOND)).isTrue(); // "1.13 KiB"
    assertThat(state.sample(1155, 0, T0 + 2 * SECOND, SECOND)).isFalse(); // "1.13 KiB"
    assertThat(state.sample(1152, 0, T0 + 3 * SECOND, SECOND)).isFalse();
  }

  @Test
  void sample_cooldownBoundary() {
    val state = opened();
    assertThat(state.sample(2048, 0, T0 + SECOND - 1, SECOND)).isFalse();
    assertThat(state.sample(2048, 0, T0 + SECOND, SECOND)).isTrue();
    assertThat(state.sample(4096, 0, T0 + 2 * SECOND - 1, SECOND)).isFalse();
    assertThat(state.sample(4096, 0, T0 + 2 * SECOND, SECOND)).isTrue();
  }

  @Test
  void sample_firstChangeWaitsForCooldownAfterOpening() {
    val state = opened();
    assertThat(state.sample(2048, 0, T0 + SECOND / 10, SECOND)).isFalse();
    // a burst that stopped before the cooldown is reported without further traffic
    assertThat(state.sample(2048, 0, T0 + SECOND, SECOND)).isTrue();
  }

  @Test
  void sample_connectionsAreIndependent() {
    val a = opened();
    val b = new TransferNotificationState();
    b.initialize(0, 0, T0 - SECOND);
    assertThat(a.sample(2048, 0, T0 + SECOND / 2, SECOND)).isFalse();
    assertThat(b.sample(2048, 0, T0 + SECOND / 2, SECOND)).isTrue();
  }

  @Test
  void sample_advancesToExactSampledPair() {
    val state = opened();
    val bytesRead = new AtomicLong(2048);
    val sampled = bytesRead.get();
    // the counter keeps moving while the signal is queued
    bytesRead.addAndGet(3072);
    assertThat(state.sample(sampled, 0, T0 + SECOND, SECOND)).isTrue();
    // later samples detect the bytes that arrived after the sampled pair
    assertThat(state.sample(bytesRead.get(), 0, T0 + 2 * SECOND, SECOND)).isTrue();
  }

  @Test
  void sample_fractionalMillisecondIntervalIsNotRoundedDown() {
    val interval = Duration.parse("PT0.0015S").toNanos();
    val state = opened();
    assertThat(state.sample(2048, 0, T0 + Duration.ofMillis(1).toNanos(), interval)).isFalse();
    assertThat(state.sample(2048, 0, T0 + interval - 1, interval)).isFalse();
    assertThat(state.sample(2048, 0, T0 + interval, interval)).isTrue();
  }
}
