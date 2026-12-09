package com.secreate.emulator.regression;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S06-WP06-03-01, S06-WP06-03-02. Параллельные доставки с одним и тем же
 * operation_id (docs/spec/04-emulator-contract.md §«Вызовы основного
 * приложения» и §«Правила контракта»: повтор operation_id воспроизводит
 * записанный исход; ограничение БД хранит каждую операцию ровно один раз).
 * Существующий набор проверяет последовательный повтор operation_id и
 * параллельные доставки только с разными operationId
 * (ExternalTaskSubmissionApiTest), поэтому гонка двух одинаковых запросов
 * раньше не фиксировалась: оба вызывающих стороны обязаны получить один
 * записанный исход без второй журнальной записи, второго исполнения
 * или сдвига счётчика временных отказов.
 */
@Testcontainers
@TestPropertySource(properties = "CALLBACK_DISPATCH_ENABLED=false")
class ParallelDuplicateOperationRegressionTest extends EmulatorRegressionApiTestBase {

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
     * S06-WP06-03-01. Восемь одновременных идентичных запросов приёма
     * (один business_task_id и один operation_id, пресет NORMAL) сериализуются
     * advisory lock в одну журнальную запись операции и ровно одно бизнес-
     * исполнение; каждый вызывающий получает подтверждение приёма 202.
     */
    @Test
    void parallelIdenticalRequestsAreReplayedAsOneRecordedAcceptance() throws Exception {
        setScenario(loginOwner(), "NORMAL");
        UUID businessTaskId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        List<ResponseEntity<String>> responses = postConcurrently(businessTaskId, operationId, 8);

        for (ResponseEntity<String> response : responses) {
            assertThat(response.getStatusCode().value()).isEqualTo(202);
            JsonNode body = objectMapper.readTree(response.getBody());
            assertThat(body.get("businessTaskId").asText()).isEqualTo(businessTaskId.toString());
            assertThat(body.get("operationId").asText()).isEqualTo(operationId.toString());
            assertThat(body.get("status").asText()).isEqualTo("ACCEPTED");
        }
        assertThat(countByBusinessTaskId("external_task", businessTaskId)).isEqualTo(1);
        assertThat(countByBusinessTaskId("incoming_operation", businessTaskId)).isEqualTo(1);
        assertThat(latestOperationOutcome(businessTaskId)).isEqualTo("ACCEPTED");
        assertThat(countByBusinessTaskId("execution", businessTaskId)).isEqualTo(1);
        assertThat(countByBusinessTaskId("result", businessTaskId)).isEqualTo(1);
        assertThat(taskField(businessTaskId, "status", String.class)).isEqualTo("EXECUTION_SUCCEEDED");
    }

    /**
     * S06-WP06-03-02. Та же гонка под THREE_TEMPORARY_FAILURES: первый запрос
     * записывает временную ошибку 503, остальные воспроизводят её без второй
     * операции и без повторного увеличения счётчика временных отказов.
     */
    @Test
    void parallelIdenticalTemporaryRejectionsLeaveSingleOperationAndOneCounterStep() throws Exception {
        setScenario(loginOwner(), "THREE_TEMPORARY_FAILURES");
        UUID businessTaskId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        List<ResponseEntity<String>> responses = postConcurrently(businessTaskId, operationId, 8);

        for (ResponseEntity<String> response : responses) {
            assertThat(response.getStatusCode().value()).isEqualTo(503);
            JsonNode error = objectMapper.readTree(response.getBody());
            assertThat(error.get("code").asText()).isEqualTo("TEMPORARILY_UNAVAILABLE");
            assertThat(error.get("status").asInt()).isEqualTo(503);
        }
        assertThat(countByBusinessTaskId("external_task", businessTaskId)).isEqualTo(1);
        assertThat(countByBusinessTaskId("incoming_operation", businessTaskId)).isEqualTo(1);
        assertThat(latestOperationOutcome(businessTaskId)).isEqualTo("TEMPORARY_ERROR");
        assertThat(taskField(businessTaskId, "temporary_failure_count", Integer.class))
                .as("гонка одинаковых запросов добавляет ровно один шаг счётчика").isEqualTo(1);
        assertThat(countByBusinessTaskId("execution", businessTaskId)).isZero();
        assertThat(countByBusinessTaskId("result", businessTaskId)).isZero();
    }

    private List<ResponseEntity<String>> postConcurrently(UUID businessTaskId, UUID operationId, int threads)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return postTask(businessTaskId, operationId);
                }));
            }
            ready.await();
            go.countDown();
            List<ResponseEntity<String>> responses = new ArrayList<>();
            for (Future<ResponseEntity<String>> future : futures) {
                responses.add(future.get());
            }
            return responses;
        } finally {
            pool.shutdownNow();
        }
    }
}
