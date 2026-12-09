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
 * S06-WP06-03-06, S06-WP06-03-07. Точные границы пресета
 * PERMANENT_CONTENT_REJECTION (docs/spec/04-emulator-contract.md
 * §«Фиксированные пресеты»: постоянная ошибка валидации 422 до исполнения;
 * §«Правила контракта»: каждый входящий запрос создаёт отдельную запись
 * операции). Существующая проверка покрывает одиночный отказ, поэтому
 * накопление журнала при повторных доставках и поведение гонки одинаковых
 * запросов под постоянным отказом раньше не фиксировались.
 */
@Testcontainers
@TestPropertySource(properties = "CALLBACK_DISPATCH_ENABLED=false")
class PermanentRejectionRepeatBoundaryRegressionTest extends EmulatorRegressionApiTestBase {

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
     * S06-WP06-03-06. Каждая новая доставка под PERMANENT_CONTENT_REJECTION
     * отклоняется 422 с кодом PERMANENT_CONTENT_REJECTION и журналируется как
     * отдельная операция; бизнес-поля первого контакта сохраняются, исполнений
     * и результатов нет, задание остаётся в REJECTED_CONTENT.
     */
    @Test
    void everyNewDeliveryUnderPermanentRejectionIsJournaledAndRejected() throws Exception {
        setScenario(loginOwner(), "PERMANENT_CONTENT_REJECTION");
        UUID businessTaskId = UUID.randomUUID();

        ResponseEntity<String> first = postTask(businessTaskId, UUID.randomUUID(), "Первое название", "Первое описание");
        assertThat(first.getStatusCode().value()).isEqualTo(422);
        JsonNode firstError = objectMapper.readTree(first.getBody());
        assertThat(firstError.get("code").asText()).isEqualTo("PERMANENT_CONTENT_REJECTION");
        assertThat(firstError.get("status").asInt()).isEqualTo(422);

        ResponseEntity<String> second = postTask(businessTaskId, UUID.randomUUID(), "Другое название", "Другое описание");
        assertThat(second.getStatusCode().value()).isEqualTo(422);
        assertThat(objectMapper.readTree(second.getBody()).get("code").asText())
                .isEqualTo("PERMANENT_CONTENT_REJECTION");

        assertThat(countByBusinessTaskId("incoming_operation", businessTaskId)).isEqualTo(2);
        assertThat(latestOperationOutcome(businessTaskId)).isEqualTo("PERMANENT_REJECTION");
        List<String> errorCodes = jdbcTemplate.queryForList(
                "SELECT io.error_code FROM incoming_operation io JOIN external_task t ON t.id = io.task_id "
                        + "WHERE t.business_task_id = ? ORDER BY io.id", String.class, businessTaskId);
        assertThat(errorCodes).containsExactly("PERMANENT_CONTENT_REJECTION", "PERMANENT_CONTENT_REJECTION");

        assertThat(countByBusinessTaskId("external_task", businessTaskId)).isEqualTo(1);
        assertThat(taskField(businessTaskId, "status", String.class)).isEqualTo("REJECTED_CONTENT");
        assertThat(taskField(businessTaskId, "title", String.class))
                .as("бизнес-поля первого контакта не перезаписываются повторной доставкой")
                .isEqualTo("Первое название");
        assertThat(countByBusinessTaskId("execution", businessTaskId)).isZero();
        assertThat(countByBusinessTaskId("result", businessTaskId)).isZero();
    }

    /**
     * S06-WP06-03-07. Восемь одновременных идентичных запросов под
     * PERMANENT_CONTENT_REJECTION сериализуются в одну журнальную запись и
     * воспроизводят записанный отказ 422 без исполнения и второй операции.
     */
    @Test
    void parallelIdenticalPermanentRejectionsReplaySingleRecordedRejection() throws Exception {
        setScenario(loginOwner(), "PERMANENT_CONTENT_REJECTION");
        UUID businessTaskId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        int threads = 8;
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
            for (Future<ResponseEntity<String>> future : futures) {
                ResponseEntity<String> response = future.get();
                assertThat(response.getStatusCode().value()).isEqualTo(422);
                assertThat(objectMapper.readTree(response.getBody()).get("code").asText())
                        .isEqualTo("PERMANENT_CONTENT_REJECTION");
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(countByBusinessTaskId("external_task", businessTaskId)).isEqualTo(1);
        assertThat(countByBusinessTaskId("incoming_operation", businessTaskId))
                .as("гонка одинаковых запросов добавляет ровно одну операцию").isEqualTo(1);
        assertThat(latestOperationOutcome(businessTaskId)).isEqualTo("PERMANENT_REJECTION");
        assertThat(countByBusinessTaskId("execution", businessTaskId)).isZero();
        assertThat(countByBusinessTaskId("result", businessTaskId)).isZero();
        assertThat(taskField(businessTaskId, "status", String.class)).isEqualTo("REJECTED_CONTENT");
    }
}
