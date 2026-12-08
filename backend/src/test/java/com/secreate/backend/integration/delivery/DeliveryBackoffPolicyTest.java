package com.secreate.backend.integration.delivery;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Экспоненциальная пауза повтора с jitter и потолком: рост, ограничение
 * максимумом и границы jitter при фиксированном генераторе — без реальных
 * длительных ожиданий.
 */
class DeliveryBackoffPolicyTest {

    @Test
    void delayGrowsExponentiallyAndCapsAtMaximum() {
        DeliveryBackoffPolicy policy = new DeliveryBackoffPolicy(
                Duration.ofSeconds(1), Duration.ofSeconds(5), 0.0, new Random(1));

        assertThat(policy.nextDelay(1)).isEqualTo(Duration.ofSeconds(1));
        assertThat(policy.nextDelay(2)).isEqualTo(Duration.ofSeconds(2));
        assertThat(policy.nextDelay(3)).isEqualTo(Duration.ofSeconds(4));
        assertThat(policy.nextDelay(4)).isEqualTo(Duration.ofSeconds(5));
        assertThat(policy.nextDelay(10)).isEqualTo(Duration.ofSeconds(5));
        assertThat(policy.nextDelay(1000)).isEqualTo(Duration.ofSeconds(5));
    }

    @Test
    void jitterKeepsDelayWithinBoundedRangeAndNeverAboveMaximum() {
        DeliveryBackoffPolicy policy = new DeliveryBackoffPolicy(
                Duration.ofSeconds(2), Duration.ofSeconds(30), 0.5, new Random(42));

        for (int attempt = 1; attempt <= 20; attempt++) {
            Duration delay = policy.nextDelay(attempt);
            long cappedBase = Math.min(2L << (Math.min(attempt, 5) - 1), 30);
            long upperMillis = Math.min(cappedBase * 1500, 30_000);
            assertThat(delay.toMillis()).isBetween(cappedBase * 500, upperMillis);
            assertThat(delay).isLessThanOrEqualTo(Duration.ofSeconds(30));
            assertThat(delay).isGreaterThanOrEqualTo(Duration.ZERO);
        }
    }

    @Test
    void rejectsInvalidConfiguration() {
        assertThatThrownBy(() -> new DeliveryBackoffPolicy(
                Duration.ZERO, Duration.ofSeconds(5), 0.0, new Random(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeliveryBackoffPolicy(
                Duration.ofSeconds(5), Duration.ofSeconds(1), 0.0, new Random(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeliveryBackoffPolicy(
                Duration.ofSeconds(1), Duration.ofSeconds(5), 1.5, new Random(1)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
