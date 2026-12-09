package com.secreate.backend.regression.unit.reconciliation;

import com.secreate.backend.integration.reconciliation.ReconciliationProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Модульная проверка границ курсорной выборки сверки (WP-06-01): контракт
 * pageLimit 1..1000 и положительный предохранитель числа страниц запуска
 * (docs/spec/02-domain-rules.md §"Повторы и ошибки": сверка забирает пропущенные
 * результаты курсором; П13).
 */
class ReconciliationPropertiesUnitTest {

    private static ReconciliationProperties properties(int pageLimit, int maxPagesPerRun) {
        return new ReconciliationProperties("http://localhost:8080", "token",
                Duration.ofSeconds(1), Duration.ofSeconds(1), pageLimit, maxPagesPerRun,
                Duration.ofSeconds(5));
    }

    @Test
    @DisplayName("S06-WP06-01-26: pageLimit в границах контракта 1..1000, недопустимые значения отклоняются")
    void pageLimitBoundsAreEnforcedAndMaxPagesPerRunIsPositive() {
        assertThatCode(() -> properties(1, 1)).doesNotThrowAnyException();
        assertThatCode(() -> properties(1000, 100)).doesNotThrowAnyException();

        assertThatThrownBy(() -> properties(0, 1)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("pageLimit");
        assertThatThrownBy(() -> properties(1001, 1)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("pageLimit");
        assertThatThrownBy(() -> properties(-5, 1)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("pageLimit");
        assertThatThrownBy(() -> properties(100, 0)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxPagesPerRun");
    }
}
