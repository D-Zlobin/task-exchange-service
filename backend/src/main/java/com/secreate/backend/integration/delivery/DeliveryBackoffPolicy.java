package com.secreate.backend.integration.delivery;

import java.time.Duration;
import java.util.Random;

/**
 * Экспоненциальная пауза повтора с jitter и потолком: пауза попытки n
 * (нумерация с 1) равна min(base * 2^(n-1), max), затем умножается на
 * множитель (1 ± jitter). Источник случайности инжектируется, чтобы тесты
 * были детерминированными; счётчик попыток хранится в БД и не сбрасывается.
 */
public class DeliveryBackoffPolicy {

    private final Duration baseDelay;
    private final Duration maxDelay;
    private final double jitterRatio;
    private final Random random;

    public DeliveryBackoffPolicy(Duration baseDelay, Duration maxDelay,
                                 double jitterRatio, Random random) {
        if (baseDelay.isNegative() || baseDelay.isZero()) {
            throw new IllegalArgumentException("Базовая пауза повтора должна быть положительной");
        }
        if (maxDelay.compareTo(baseDelay) < 0) {
            throw new IllegalArgumentException("Потолок паузы не должен быть меньше базовой паузы");
        }
        if (jitterRatio < 0 || jitterRatio > 1) {
            throw new IllegalArgumentException("Jitter должен быть в диапазоне [0, 1]");
        }
        this.baseDelay = baseDelay;
        this.maxDelay = maxDelay;
        this.jitterRatio = jitterRatio;
        this.random = random;
    }

    /**
     * Пауза перед следующей попыткой; attemptCount — уже выполненное число
     * физических отправок (не меньше 1).
     */
    public Duration nextDelay(int attemptCount) {
        int exponent = Math.max(0, attemptCount - 1);
        long cappedMillis = baseDelay.toMillis();
        for (int i = 0; i < exponent && cappedMillis < maxDelay.toMillis(); i++) {
            cappedMillis = Math.min(maxDelay.toMillis(), cappedMillis * 2);
        }
        double multiplier = 1.0 + (random.nextDouble() * 2 - 1.0) * jitterRatio;
        long millis = (long) (cappedMillis * multiplier);
        return Duration.ofMillis(Math.max(0, Math.min(maxDelay.toMillis(), millis)));
    }
}
