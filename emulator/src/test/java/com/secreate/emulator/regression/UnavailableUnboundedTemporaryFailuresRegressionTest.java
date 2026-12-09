package com.secreate.emulator.regression;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S06-WP06-03-04, S06-WP06-03-05. Точные границы пресета UNAVAILABLE
 * (docs/spec/04-emulator-contract.md §«Фиксированные пресеты»: временная
 * ошибка 503, исполнение не начинается, консоль остаётся доступной; счётчик
 * временных отказов не имеет потолка — эмуляторская сторона неограниченных
 * временных повторов П07). Существующая проверка UNAVAILABLE отправляет один
 * запрос, поэтому накопление счётчика за пределами любого порога и его
 * сохранение при восстановлении NORMAL раньше не фиксировались.
 */
@Testcontainers
@TestPropertySource(properties = "CALLBACK_DISPATCH_ENABLED=false")
class UnavailableUnboundedTemporaryFailuresRegressionTest extends EmulatorRegressionApiTestBase {

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void emulatorDatabase(DynamicPropertyRegistry registry) {
        registry.add("EMULATOR_DB_URL", POSTGRES::getJdbcUrl);
        registry.add("EMULATOR_DB_USERNAME", POSTGRES::getUsername);
        registry.add("EMULATOR_DB_PASSWORD", POSTGRES::getPassword);
    }

    /**
     * S06-WP06-03-04. Шесть последовательных доставок под UNAVAILABLE — все
     * получают 503 TEMPORARILY_UNAVAILABLE, каждая журналируется отдельной
     * операцией, счётчик растёт до шести без перевода задания в окончательную
     * ошибку, исполнений и результатов нет, консоль владельца остаётся
     * доступной и показывает активный пресет.
     */
    @Test
    void unavailableKeepsRejectingWithoutFailureCapAndStaysOperable() throws Exception {
        String cookie = loginOwner();
        setScenario(cookie, "UNAVAILABLE");
        UUID businessTaskId = UUID.randomUUID();

        for (int i = 1; i <= 6; i++) {
            ResponseEntity<String> response = postTask(businessTaskId, UUID.randomUUID());
            assertThat(response.getStatusCode().value()).as("доставка %s", i).isEqualTo(503);
            assertThat(objectMapper.readTree(response.getBody()).get("code").asText())
                    .isEqualTo("TEMPORARILY_UNAVAILABLE");
        }

        assertThat(taskField(businessTaskId, "status", String.class)).isEqualTo("NOT_ACCEPTED");
        assertThat(taskField(businessTaskId, "temporary_failure_count", Integer.class))
                .as("UNAVAILABLE не имеет потолка временных отказов").isEqualTo(6);
        assertThat(countByBusinessTaskId("incoming_operation", businessTaskId)).isEqualTo(6);
        assertThat(latestOperationOutcome(businessTaskId)).isEqualTo("TEMPORARY_ERROR");
        assertThat(countByBusinessTaskId("execution", businessTaskId)).isZero();
        assertThat(countByBusinessTaskId("result", businessTaskId)).isZero();

        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.COOKIE, cookie);
        ResponseEntity<String> state = restTemplate.exchange("/management/api/state", HttpMethod.GET,
                new HttpEntity<>(headers), String.class);
        assertThat(state.getStatusCode().value())
                .as("консоль владельца доступна при UNAVAILABLE").isEqualTo(200);
        assertThat(objectMapper.readTree(state.getBody()).get("activeScenario").asText()).isEqualTo("UNAVAILABLE");
    }

    /**
     * S06-WP06-03-05. Восстановление после NORMAL: задание, накопившее три
     * временных отказа под UNAVAILABLE, при следующей доставке принимается,
     * исполняется ровно один раз, а сохранённый счётчик временных отказов не
     * сбрасывается (П07: задание не теряется, бизнес-исполнение одно).
     */
    @Test
    void normalRecoveryPreservesFailureCounterAndExecutesOnce() throws Exception {
        String cookie = loginOwner();
        setScenario(cookie, "UNAVAILABLE");
        UUID businessTaskId = UUID.randomUUID();
        for (int i = 1; i <= 3; i++) {
            assertThat(postTask(businessTaskId, UUID.randomUUID()).getStatusCode().value())
                    .as("временный отказ %s", i).isEqualTo(503);
        }

        setScenario(cookie, "NORMAL");
        ResponseEntity<String> accepted = postTask(businessTaskId, UUID.randomUUID());
        assertThat(accepted.getStatusCode().value()).isEqualTo(202);
        assertThat(objectMapper.readTree(accepted.getBody()).get("status").asText()).isEqualTo("ACCEPTED");

        assertThat(taskField(businessTaskId, "temporary_failure_count", Integer.class))
                .as("счётчик временных отказов сохраняется после восстановления NORMAL").isEqualTo(3);
        assertThat(countByBusinessTaskId("incoming_operation", businessTaskId)).isEqualTo(4);
        assertThat(countByBusinessTaskId("execution", businessTaskId)).isEqualTo(1);
        assertThat(countByBusinessTaskId("result", businessTaskId)).isEqualTo(1);
        assertThat(taskField(businessTaskId, "status", String.class)).isEqualTo("EXECUTION_SUCCEEDED");
    }
}
