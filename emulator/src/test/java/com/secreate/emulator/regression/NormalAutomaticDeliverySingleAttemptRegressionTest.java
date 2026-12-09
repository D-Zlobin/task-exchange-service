package com.secreate.emulator.regression;

import com.secreate.emulator.callback.CallbackReceiverServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S06-WP06-03-03. Точная граница пресета NORMAL (docs/spec/04-emulator-contract.md
 * §«Фиксированные пресеты»: «результат автоматически доставляется без дублей»):
 * после подтверждённой доставки последующие циклы планировщика callback не
 * создают ни второй попытки, ни второй команды, ни второй записи аудита.
 * Существующие проверки диспетчера (AutomaticCallbackDispatchTest) дожидаются
 * первой доставки, но не наблюдают последующие циклы после неё.
 */
@Testcontainers
class NormalAutomaticDeliverySingleAttemptRegressionTest extends EmulatorRegressionApiTestBase {

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    private static final CallbackReceiverServer RECEIVER = startReceiver();

    private static CallbackReceiverServer startReceiver() {
        try {
            return CallbackReceiverServer.start();
        } catch (IOException exception) {
            throw new IllegalStateException("Не удалось запустить HTTP-получатель callback", exception);
        }
    }

    @DynamicPropertySource
    static void emulatorDatabase(DynamicPropertyRegistry registry) {
        registry.add("EMULATOR_DB_URL", POSTGRES::getJdbcUrl);
        registry.add("EMULATOR_DB_USERNAME", POSTGRES::getUsername);
        registry.add("EMULATOR_DB_PASSWORD", POSTGRES::getPassword);
    }

    @DynamicPropertySource
    static void callbackTarget(DynamicPropertyRegistry registry) {
        registry.add("MAIN_BACKEND_BASE_URL", RECEIVER::baseUrl);
        registry.add("CALLBACK_DISPATCH_INTERVAL_MS", () -> "200");
        registry.add("CALLBACK_READ_TIMEOUT_MS", () -> "1500");
    }

    @BeforeEach
    void cleanJournalsAndReceiver() {
        RECEIVER.reset();
        jdbcTemplate.update("DELETE FROM idempotency_key");
        jdbcTemplate.update("DELETE FROM external_audit");
        jdbcTemplate.update("DELETE FROM delivery_attempt");
        jdbcTemplate.update("DELETE FROM delivery_command");
        jdbcTemplate.update("DELETE FROM result");
        jdbcTemplate.update("DELETE FROM execution");
        jdbcTemplate.update("DELETE FROM incoming_operation");
        jdbcTemplate.update("DELETE FROM external_task");
        jdbcTemplate.update("UPDATE scenario_state SET active_preset = 'NORMAL', updated_by_owner_account_id = NULL "
                + "WHERE id = 1");
    }

    /**
     * S06-WP06-03-03. Результат NORMAL доставляется ровно один раз: наблюдение
     * не менее четырёх циклов диспетчера (интервал 200 мс) после подтверждения
     * DELIVERED не добавляет попыток, команд и записей аудита, а получатель
     * видит единственный callback с каноническим путём и сервисным токеном.
     */
    @Test
    void normalAutomaticDeliveryNeverRepeatsAfterSuccessAcrossDispatcherCycles() throws Exception {
        UUID businessTaskId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        ResponseEntity<String> submitted = postTask(businessTaskId, operationId);
        assertThat(submitted.getStatusCode().value()).isEqualTo(202);

        long seq = jdbcTemplate.queryForObject(
                "SELECT r.seq FROM result r JOIN external_task t ON t.id = r.task_id "
                        + "WHERE t.business_task_id = ?", Long.class, businessTaskId);
        String resultId = jdbcTemplate.queryForObject(
                "SELECT result_id::text FROM result WHERE seq = ?", String.class, seq);

        awaitUntil("результат доставлен ровно одной попыткой", Duration.ofSeconds(10),
                () -> "DELIVERED".equals(deliveryStatus(seq)) && successAttemptsFor(seq) == 1);

        // Не менее четырёх циклов планировщика после подтверждённой доставки.
        Thread.sleep(900);

        assertThat(successAttemptsFor(seq))
                .as("последующие циклы диспетчера не дублируют доставленный результат").isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM delivery_attempt WHERE result_seq = ?", Long.class, seq)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM delivery_command", Long.class)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM external_audit WHERE action = 'RESULT_DELIVERED'", Long.class)).isEqualTo(1);
        assertThat(deliveryStatus(seq)).isEqualTo("DELIVERED");

        assertThat(RECEIVER.requests()).hasSize(1);
        CallbackReceiverServer.CapturedRequest request = RECEIVER.requests().get(0);
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/api/integration/results");
        assertThat(request.serviceToken()).isEqualTo(SERVICE_TOKEN);
        assertThat(objectMapper.readTree(request.body()).get("resultId").asText()).isEqualTo(resultId);
    }

    private String deliveryStatus(long seq) {
        return jdbcTemplate.queryForObject("SELECT delivery_status FROM result WHERE seq = ?",
                String.class, seq);
    }

    private long successAttemptsFor(long seq) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM delivery_attempt WHERE result_seq = ? AND status = 'SUCCESS'",
                Long.class, seq);
        return count == null ? 0 : count;
    }

    private static void awaitUntil(String description, Duration timeout, ThrowingCondition condition) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            try {
                if (condition.check()) {
                    return;
                }
            } catch (Exception exception) {
                throw new AssertionError("Ожидание '" + description + "' завершилось ошибкой", exception);
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw new AssertionError("Таймаут ожидания: " + description);
    }

    @FunctionalInterface
    private interface ThrowingCondition {
        boolean check() throws Exception;
    }
}
