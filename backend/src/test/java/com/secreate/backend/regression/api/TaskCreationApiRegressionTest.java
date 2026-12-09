package com.secreate.backend.regression.api;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * S06-WP06-02-01…03 — создание заданий через полный серверный стек (реальная
 * цепочка безопасности, реальные бины, реальная PostgreSQL 16): атомарность
 * «задание + очередь + история» одним коммитом, идемпотентность ключа при
 * параллельных HTTP-запросах и раздельность намеренно одинаковых заданий
 * (доменные правила обработки п.1–3; П03.2–3, П03.9–10, П14.1).
 */
@SpringBootTest(properties = {
        "secreate.delivery.scheduler-initial-delay=PT10M",
        "secreate.delivery.scheduler-delay=PT10M",
        "secreate.reconciliation.scheduler-initial-delay=PT10M",
        "secreate.reconciliation.scheduler-delay=PT10M",
        "secreate.delivery.service-token=" + RegressionApiTestBase.SERVICE_TOKEN,
        "secreate.reconciliation.service-token=" + RegressionApiTestBase.SERVICE_TOKEN
})
@AutoConfigureMockMvc
class TaskCreationApiRegressionTest extends RegressionApiTestBase {

    @Test
    void s06Wp060201_httpCreationIsAtomicAcrossTaskQueueAndHistory() throws Exception {
        String initiator = login("initiator", "initiator-password");
        String key = "s06-create-atomic-" + UUID.randomUUID();

        String body = mockMvc.perform(post("/api/tasks")
                        .cookie(session(initiator))
                        .header("Idempotency-Key", key)
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Атомарное создание\",\"description\":\"один коммит трёх записей\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.userStatus").value("SENDING"))
                .andReturn().getResponse().getContentAsString();
        UUID businessTaskId = UUID.fromString(objectMapper.readTree(body).get("businessTaskId").asText());

        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM tasks WHERE business_task_id = ?",
                Long.class, businessTaskId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM delivery_queue WHERE business_task_id = ? AND exchange_state = 'PENDING_SEND'",
                Long.class, businessTaskId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM task_history WHERE business_task_id = ? AND event_type = 'TASK_CREATED'",
                Long.class, businessTaskId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM creation_keys WHERE idempotency_key = ?", Long.class, key))
                .isEqualTo(1);
        // Задание не подтверждено внешним приёмом: фактическое исполнение неизвестно.
        assertThat(jdbcTemplate.queryForObject(
                "SELECT latest_received_result_id IS NULL FROM tasks WHERE business_task_id = ?",
                Boolean.class, businessTaskId)).isTrue();
    }

    @Test
    void s06Wp060202_parallelHttpCreatesWithSameKeyProduceSingleTask() throws Exception {
        String initiator = login("initiator", "initiator-password");
        String key = "s06-create-race-" + UUID.randomUUID();
        String payload = "{\"title\":\"Параллельный ключ\",\"description\":\"шесть одновременных запросов\"}";

        int threads = 6;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return mockMvc.perform(post("/api/tasks")
                                    .cookie(session(initiator))
                                    .header("Idempotency-Key", key)
                                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                                    .content(payload))
                            .andReturn().getResponse().getContentAsString();
                }));
            }
            ready.await();
            start.countDown();

            List<String> bodies = new ArrayList<>();
            for (Future<String> future : futures) {
                bodies.add(future.get(60, TimeUnit.SECONDS));
            }

            List<UUID> ids = new ArrayList<>();
            for (String responseBody : bodies) {
                ids.add(UUID.fromString(objectMapper.readTree(responseBody).get("businessTaskId").asText()));
            }
            assertThat(ids.stream().distinct()).as("все ответы — одно задание").hasSize(1);
            UUID businessTaskId = ids.get(0);

            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM tasks", Long.class)).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM delivery_queue", Long.class)).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM task_history WHERE event_type = 'TASK_CREATED'", Long.class))
                    .isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM creation_keys", Long.class)).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT business_task_id FROM tasks", UUID.class)).isEqualTo(businessTaskId);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void s06Wp060203_intentionalIdenticalTasksStaySeparate() throws Exception {
        String initiator = login("initiator", "initiator-password");
        String payload = "{\"title\":\"Одинаковое название\",\"description\":\"одинаковое описание\"}";

        mockMvc.perform(post("/api/tasks")
                        .cookie(session(initiator))
                        .header("Idempotency-Key", "s06-create-dup-a-" + UUID.randomUUID())
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/api/tasks")
                        .cookie(session(initiator))
                        .header("Idempotency-Key", "s06-create-dup-b-" + UUID.randomUUID())
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated());

        // Совпадение полей не объединяет задания: два независимых черновика — два задания.
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM tasks", Long.class)).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM delivery_queue", Long.class)).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(DISTINCT business_task_id) FROM tasks", Long.class)).isEqualTo(2);
    }
}
