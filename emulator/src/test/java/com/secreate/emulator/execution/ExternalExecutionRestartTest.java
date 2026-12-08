package com.secreate.emulator.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Состояние внешнего приёма переживает перезапуск эмулятора: задания, журнал
 * операций, ровно одно исполнение и первичный результат сохраняются в БД;
 * повторная доставка после перезапуска не создаёт второе исполнение.
 */
@Testcontainers
class ExternalExecutionRestartTest {

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    private static final String TOKEN = "secreate-local-service-token";

    @Test
    void journalExecutionAndResultSurviveRestart() throws Exception {
        UUID businessTaskId = UUID.randomUUID();
        UUID firstOperationId = UUID.randomUUID();
        UUID secondOperationId = UUID.randomUUID();
        UUID repeatAfterRestartOperationId = UUID.randomUUID();

        ConfigurableApplicationContext first = start();
        try {
            assertThat(submit(port(first), businessTaskId, firstOperationId)).isEqualTo(202);
            assertThat(submit(port(first), businessTaskId, secondOperationId)).isEqualTo(202);
        } finally {
            first.close();
        }

        ConfigurableApplicationContext second = start();
        try {
            JdbcTemplate jdbc = second.getBean(JdbcTemplate.class);
            assertThat(count(jdbc, "external_task")).isEqualTo(1);
            assertThat(count(jdbc, "incoming_operation")).isEqualTo(2);
            assertThat(count(jdbc, "execution")).isEqualTo(1);
            assertThat(count(jdbc, "result")).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT status FROM external_task WHERE business_task_id = ?",
                    String.class, businessTaskId)).isEqualTo("EXECUTION_SUCCEEDED");
            assertThat(jdbc.queryForObject("SELECT active_preset FROM scenario_state WHERE id = 1",
                    String.class)).isEqualTo("NORMAL");
            Long latestResultSeq = jdbc.queryForObject(
                    "SELECT latest_result_seq FROM external_task WHERE business_task_id = ?",
                    Long.class, businessTaskId);
            assertThat(latestResultSeq).isNotNull();
            assertThat(jdbc.queryForObject("SELECT delivery_status FROM result WHERE seq = ?",
                    String.class, latestResultSeq)).isEqualTo("PENDING");
            assertThat(jdbc.queryForObject("SELECT payload -> 'processed' FROM result WHERE seq = ?",
                    Boolean.class, latestResultSeq)).isTrue();

            assertThat(submit(port(second), businessTaskId, repeatAfterRestartOperationId)).isEqualTo(202);

            assertThat(count(jdbc, "incoming_operation")).isEqualTo(3);
            assertThat(count(jdbc, "execution")).isEqualTo(1);
            assertThat(count(jdbc, "result")).isEqualTo(1);
        } finally {
            second.close();
        }
    }

    private static ConfigurableApplicationContext start() {
        return new SpringApplicationBuilder(com.secreate.emulator.EmulatorApplication.class)
                .web(WebApplicationType.SERVLET)
                .properties(Map.of(
                        "EMULATOR_DB_URL", POSTGRES.getJdbcUrl(),
                        "EMULATOR_DB_USERNAME", POSTGRES.getUsername(),
                        "EMULATOR_DB_PASSWORD", POSTGRES.getPassword(),
                        "SERVER_PORT", "0"))
                .run();
    }

    private static String port(ConfigurableApplicationContext context) {
        return context.getEnvironment().getProperty("local.server.port");
    }

    private static int submit(String port, UUID businessTaskId, UUID operationId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("businessTaskId", businessTaskId.toString());
        body.put("operationId", operationId.toString());
        body.put("title", "Название");
        body.put("description", "Описание");
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Service-Token", TOKEN);
        ResponseEntity<String> response = new RestTemplate().postForEntity(
                "http://localhost:" + port + "/external-api/tasks",
                new HttpEntity<>(new ObjectMapper().writeValueAsString(body), headers),
                String.class);
        assertThat(response.getBody()).isNotNull();
        JsonNode payload = new ObjectMapper().readTree(response.getBody());
        assertThat(payload.get("status").asText()).isEqualTo("ACCEPTED");
        assertThat(payload.get("operationId").asText()).isEqualTo(operationId.toString());
        return response.getStatusCode().value();
    }

    private static long count(JdbcTemplate jdbc, String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }
}
