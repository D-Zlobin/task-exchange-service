package com.secreate.emulator.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Профильные проверки WP-02-04 против реальной PostgreSQL: сервисный токен,
 * приём по контракту (202), журнал операций, однократное исполнение,
 * параллельные доставки и валидация обязательных полей.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("local")
@Testcontainers
class ExternalTaskSubmissionApiTest {

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void emulatorDatabase(DynamicPropertyRegistry registry) {
        registry.add("EMULATOR_DB_URL", POSTGRES::getJdbcUrl);
        registry.add("EMULATOR_DB_USERNAME", POSTGRES::getUsername);
        registry.add("EMULATOR_DB_PASSWORD", POSTGRES::getPassword);
    }

    private static final String TOKEN = "secreate-local-service-token";
    private static final String URL = "/external-api/tasks";

    @Autowired
    TestRestTemplate restTemplate;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    ObjectMapper objectMapper;

    @Test
    void missingTokenIsRejectedWithoutJournalRecord() throws Exception {
        UUID businessTaskId = UUID.randomUUID();
        ResponseEntity<String> response = post(body(businessTaskId, UUID.randomUUID()), null);

        assertThat(response.getStatusCode().value()).isEqualTo(401);
        JsonNode error = objectMapper.readTree(response.getBody());
        assertThat(error.get("code").asText()).isEqualTo("UNAUTHORIZED");
        assertThat(error.get("status").asInt()).isEqualTo(401);
        assertThat(error.get("path").asText()).isEqualTo(URL);
        assertThat(error.has("fieldErrors")).isFalse();
        assertThat(countByBusinessTaskId("incoming_operation", businessTaskId)).isZero();
        assertThat(countByBusinessTaskId("external_task", businessTaskId)).isZero();
    }

    @Test
    void wrongTokenIsRejected() throws Exception {
        ResponseEntity<String> response = post(body(UUID.randomUUID(), UUID.randomUUID()), "wrong-token");

        assertThat(response.getStatusCode().value()).isEqualTo(401);
        assertThat(objectMapper.readTree(response.getBody()).get("code").asText()).isEqualTo("UNAUTHORIZED");
    }

    @Test
    void acceptanceReturns202AndRecordsSingleExecutionWithResult() throws Exception {
        UUID businessTaskId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        UUID correlationId = UUID.randomUUID();

        ResponseEntity<String> response = post(
                body(businessTaskId, operationId, "Название", "Описание", correlationId), TOKEN);

        assertThat(response.getStatusCode().value()).isEqualTo(202);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
        JsonNode payload = objectMapper.readTree(response.getBody());
        assertThat(payload.get("businessTaskId").asText()).isEqualTo(businessTaskId.toString());
        assertThat(payload.get("operationId").asText()).isEqualTo(operationId.toString());
        assertThat(payload.get("status").asText()).isEqualTo("ACCEPTED");
        assertThat(payload.has("correlationId")).isFalse();

        Map<String, Object> task = jdbcTemplate.queryForMap(
                "SELECT * FROM external_task WHERE business_task_id = ?", businessTaskId);
        assertThat(task.get("status")).isEqualTo("EXECUTION_SUCCEEDED");
        assertThat(task.get("title")).isEqualTo("Название");
        assertThat(task.get("description")).isEqualTo("Описание");
        assertThat(task.get("latest_result_seq")).isNotNull();

        List<Map<String, Object>> operations = jdbcTemplate.queryForList(
                "SELECT * FROM incoming_operation WHERE operation_id = ?", operationId);
        assertThat(operations).hasSize(1);
        Map<String, Object> operation = operations.get(0);
        assertThat(operation.get("outcome")).isEqualTo("ACCEPTED");
        assertThat(operation.get("error_code")).isNull();
        assertThat(operation.get("active_preset")).isEqualTo("NORMAL");
        assertThat(operation.get("correlation_id")).isNotNull();
        assertThat((String) jdbcTemplate.queryForObject(
                "SELECT request_payload ->> 'businessTaskId' FROM incoming_operation WHERE operation_id = ?",
                String.class, operationId)).isEqualTo(businessTaskId.toString());

        List<Map<String, Object>> executions = jdbcTemplate.queryForList(
                "SELECT e.* FROM execution e JOIN external_task t ON t.id = e.task_id "
                        + "WHERE t.business_task_id = ?", businessTaskId);
        assertThat(executions).hasSize(1);
        assertThat(executions.get(0).get("outcome")).isEqualTo("SUCCESS");
        assertThat(executions.get(0).get("trigger_operation_id")).isEqualTo(operation.get("id"));

        List<Map<String, Object>> results = jdbcTemplate.queryForList(
                "SELECT r.* FROM result r JOIN external_task t ON t.id = r.task_id "
                        + "WHERE t.business_task_id = ?", businessTaskId);
        assertThat(results).hasSize(1);
        Map<String, Object> result = results.get(0);
        assertThat(result.get("source")).isEqualTo("EXECUTION");
        assertThat(result.get("outcome")).isEqualTo("SUCCESS");
        assertThat(result.get("origin_operation_id")).isEqualTo(operation.get("id"));
        assertThat(result.get("occurred_at")).isNotNull();
        assertThat(result.get("seq")).isEqualTo(task.get("latest_result_seq"));
        assertThat(result.get("delivery_mode")).isEqualTo("AUTOMATIC");
        assertThat(result.get("delivery_status")).isEqualTo("PENDING");
        assertThat(result.get("created_under_preset")).isEqualTo("NORMAL");
        assertThat(result.get("correlation_id")).isNotNull();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT payload -> 'processed' FROM result WHERE seq = ?",
                Boolean.class, result.get("seq"))).isTrue();
    }

    @Test
    void requestWithoutCorrelationIdIsAccepted() throws Exception {
        UUID businessTaskId = UUID.randomUUID();
        ResponseEntity<String> response = post(body(businessTaskId, UUID.randomUUID()), TOKEN);

        assertThat(response.getStatusCode().value()).isEqualTo(202);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT correlation_id IS NULL FROM incoming_operation io JOIN external_task t ON t.id = io.task_id "
                        + "WHERE t.business_task_id = ?", Boolean.class, businessTaskId)).isTrue();
    }

    @Test
    void severalOperationsOfOneTaskProduceSingleExecution() throws Exception {
        UUID businessTaskId = UUID.randomUUID();

        for (int i = 0; i < 3; i++) {
            ResponseEntity<String> response = post(body(businessTaskId, UUID.randomUUID()), TOKEN);
            assertThat(response.getStatusCode().value()).isEqualTo(202);
        }

        assertThat(countByBusinessTaskId("external_task", businessTaskId)).isEqualTo(1);
        assertThat(countByBusinessTaskId("incoming_operation", businessTaskId)).isEqualTo(3);
        assertThat(countByBusinessTaskId("execution", businessTaskId)).isEqualTo(1);
        assertThat(countByBusinessTaskId("result", businessTaskId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM external_task WHERE business_task_id = ?", String.class, businessTaskId))
                .isEqualTo("EXECUTION_SUCCEEDED");
    }

    @Test
    void repeatAfterExecutionConfirmsAcceptanceWithoutSecondExecutionOrResult() throws Exception {
        UUID businessTaskId = UUID.randomUUID();
        UUID firstOperationId = UUID.randomUUID();
        assertThat(post(body(businessTaskId, firstOperationId), TOKEN).getStatusCode().value()).isEqualTo(202);

        UUID repeatOperationId = UUID.randomUUID();
        ResponseEntity<String> repeat = post(body(businessTaskId, repeatOperationId), TOKEN);

        assertThat(repeat.getStatusCode().value()).isEqualTo(202);
        assertThat(objectMapper.readTree(repeat.getBody()).get("status").asText()).isEqualTo("ACCEPTED");
        assertThat(objectMapper.readTree(repeat.getBody()).get("operationId").asText())
                .isEqualTo(repeatOperationId.toString());
        assertThat(countByBusinessTaskId("incoming_operation", businessTaskId)).isEqualTo(2);
        assertThat(countByBusinessTaskId("execution", businessTaskId)).isEqualTo(1);
        assertThat(countByBusinessTaskId("result", businessTaskId)).isEqualTo(1);
    }

    @Test
    void parallelDeliveriesAreSerializedIntoExactlyOneExecution() throws Exception {
        UUID businessTaskId = UUID.randomUUID();
        int deliveries = 8;
        ExecutorService pool = Executors.newFixedThreadPool(deliveries);
        CountDownLatch ready = new CountDownLatch(deliveries);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < deliveries; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return post(body(businessTaskId, UUID.randomUUID()), TOKEN).getStatusCode().value();
                }));
            }
            ready.await();
            go.countDown();
            for (Future<Integer> future : futures) {
                assertThat(future.get()).isEqualTo(202);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(countByBusinessTaskId("external_task", businessTaskId)).isEqualTo(1);
        assertThat(countByBusinessTaskId("incoming_operation", businessTaskId)).isEqualTo(deliveries);
        assertThat(countByBusinessTaskId("execution", businessTaskId)).isEqualTo(1);
        assertThat(countByBusinessTaskId("result", businessTaskId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM external_task WHERE business_task_id = ?", String.class, businessTaskId))
                .isEqualTo("EXECUTION_SUCCEEDED");
    }

    @Test
    void duplicateOperationIdDoesNotCreateSecondOperationAndConfirmsAcceptance() throws Exception {
        UUID businessTaskId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        assertThat(post(body(businessTaskId, operationId), TOKEN).getStatusCode().value()).isEqualTo(202);

        ResponseEntity<String> duplicate = post(body(businessTaskId, operationId), TOKEN);

        assertThat(duplicate.getStatusCode().value()).isEqualTo(202);
        assertThat(objectMapper.readTree(duplicate.getBody()).get("operationId").asText())
                .isEqualTo(operationId.toString());
        assertThat(countByBusinessTaskId("incoming_operation", businessTaskId)).isEqualTo(1);
        assertThat(countByBusinessTaskId("execution", businessTaskId)).isEqualTo(1);
    }

    @Test
    void missingRequiredFieldsAreRejectedWithFieldErrors() throws Exception {
        Map<String, Object> incomplete = new LinkedHashMap<>();
        incomplete.put("businessTaskId", UUID.randomUUID().toString());
        incomplete.put("operationId", UUID.randomUUID().toString());

        ResponseEntity<String> response = post(objectMapper.writeValueAsString(incomplete), TOKEN);

        assertThat(response.getStatusCode().value()).isEqualTo(422);
        JsonNode error = objectMapper.readTree(response.getBody());
        assertThat(error.get("code").asText()).isEqualTo("VALIDATION_ERROR");
        assertThat(error.get("path").asText()).isEqualTo(URL);
        List<String> fields = new ArrayList<>();
        error.get("fieldErrors").forEach(node -> fields.add(node.get("field").asText()));
        assertThat(fields).containsExactlyInAnyOrder("title", "description");
    }

    @Test
    void blankAndOversizedFieldsAreRejected() throws Exception {
        UUID businessTaskId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        String oversizedTitle = "x".repeat(256);

        ResponseEntity<String> oversized = post(
                body(businessTaskId, operationId, oversizedTitle, "Описание", null), TOKEN);
        assertThat(oversized.getStatusCode().value()).isEqualTo(422);
        assertThat(objectMapper.readTree(oversized.getBody()).get("code").asText()).isEqualTo("VALIDATION_ERROR");

        ResponseEntity<String> blank = post(body(businessTaskId, operationId, "Название", " ", null), TOKEN);
        assertThat(blank.getStatusCode().value()).isEqualTo(422);
        List<String> fields = new ArrayList<>();
        objectMapper.readTree(blank.getBody()).get("fieldErrors")
                .forEach(node -> fields.add(node.get("field").asText()));
        assertThat(fields).containsExactly("description");

        assertThat(countByBusinessTaskId("external_task", businessTaskId)).isZero();
        assertThat(countByBusinessTaskId("incoming_operation", businessTaskId)).isZero();
    }

    @Test
    void malformedUuidIsRejectedAsBrokenSchema() throws Exception {
        Map<String, Object> broken = new LinkedHashMap<>();
        broken.put("businessTaskId", "not-a-uuid");
        broken.put("operationId", UUID.randomUUID().toString());
        broken.put("title", "Название");
        broken.put("description", "Описание");

        ResponseEntity<String> response = post(objectMapper.writeValueAsString(broken), TOKEN);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        JsonNode error = objectMapper.readTree(response.getBody());
        assertThat(error.get("code").asText()).isEqualTo("VALIDATION_ERROR");
        assertThat(error.get("status").asInt()).isEqualTo(400);
    }

    @Test
    void unknownPropertyIsRejectedAsBrokenSchema() throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        UUID businessTaskId = UUID.randomUUID();
        body.put("businessTaskId", businessTaskId.toString());
        body.put("operationId", UUID.randomUUID().toString());
        body.put("title", "Название");
        body.put("description", "Описание");
        body.put("unexpected", true);

        ResponseEntity<String> response = post(objectMapper.writeValueAsString(body), TOKEN);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(objectMapper.readTree(response.getBody()).get("code").asText()).isEqualTo("VALIDATION_ERROR");
        assertThat(countByBusinessTaskId("external_task", businessTaskId)).isZero();
    }

    @Test
    void malformedJsonIsRejected() throws Exception {
        ResponseEntity<String> response = post("{not json", TOKEN);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(objectMapper.readTree(response.getBody()).get("code").asText()).isEqualTo("VALIDATION_ERROR");
    }

    private ResponseEntity<String> post(String body, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            headers.set("X-Service-Token", token);
        }
        return restTemplate.postForEntity(URL, new HttpEntity<>(body, headers), String.class);
    }

    private String body(UUID businessTaskId, UUID operationId) throws Exception {
        return body(businessTaskId, operationId, "Название", "Описание", null);
    }

    private String body(UUID businessTaskId, UUID operationId, String title, String description,
                        UUID correlationId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("businessTaskId", businessTaskId.toString());
        body.put("operationId", operationId.toString());
        body.put("title", title);
        body.put("description", description);
        if (correlationId != null) {
            body.put("correlationId", correlationId.toString());
        }
        return objectMapper.writeValueAsString(body);
    }

    private long countByBusinessTaskId(String table, UUID businessTaskId) {
        if ("external_task".equals(table)) {
            return jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM external_task WHERE business_task_id = ?", Long.class, businessTaskId);
        }
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM " + table + " t JOIN external_task et ON et.id = t.task_id "
                        + "WHERE et.business_task_id = ?", Long.class, businessTaskId);
    }
}
