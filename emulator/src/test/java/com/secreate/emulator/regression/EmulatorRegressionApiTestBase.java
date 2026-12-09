package com.secreate.emulator.regression;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Общие помощники регрессионного набора WP-06-03 (S06-WP06-03-01…07) поверх
 * полного контекста эмулятора на случайном порту. Каждый тестовый класс
 * объявляет собственный PostgreSQL 16 Testcontainers и собственный
 * @DynamicPropertySource (паттерн большинства классов модуля): раздельные
 * контейнер и контекст исключают перекрёстное влияние тестовых классов через
 * сохранённый пресет и журналы. Основная БД и основное приложение не
 * используются.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("local")
public abstract class EmulatorRegressionApiTestBase {

    protected static final String SERVICE_TOKEN = "secreate-local-service-token";
    protected static final String TASKS_URL = "/external-api/tasks";
    protected static final String OWNER_LOGIN = "owner";
    protected static final String OWNER_PASSWORD = "owner-password";
    protected static final String SESSION_COOKIE_NAME = "EMULATOR_OWNER_SESSION";

    @Autowired
    protected TestRestTemplate restTemplate;

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    @Autowired
    protected ObjectMapper objectMapper;

    /** Доставка внешнего задания по сервисному токену. */
    protected ResponseEntity<String> postTask(UUID businessTaskId, UUID operationId,
                                              String title, String description) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Service-Token", SERVICE_TOKEN);
        String body = """
                {"businessTaskId":"%s","operationId":"%s","title":"%s","description":"%s"}
                """.formatted(businessTaskId, operationId, title, description);
        return restTemplate.postForEntity(TASKS_URL, new HttpEntity<>(body, headers), String.class);
    }

    protected ResponseEntity<String> postTask(UUID businessTaskId, UUID operationId) {
        return postTask(businessTaskId, operationId, "Название", "Описание");
    }

    /** Вход владельца; возвращает cookie-заголовок сессии консоли. */
    protected String loginOwner() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        String body = "{\"login\":\"" + OWNER_LOGIN + "\",\"password\":\"" + OWNER_PASSWORD + "\"}";
        ResponseEntity<String> response = restTemplate.postForEntity("/management/api/auth/login",
                new HttpEntity<>(body, headers), String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        List<String> setCookies = response.getHeaders().get(HttpHeaders.SET_COOKIE);
        assertThat(setCookies).isNotNull();
        String cookie = setCookies.stream()
                .filter(value -> value.startsWith(SESSION_COOKIE_NAME + "="))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Нет Set-Cookie сессии владельца"));
        String valuePart = cookie.substring((SESSION_COOKIE_NAME + "=").length());
        int delimiter = valuePart.indexOf(';');
        return SESSION_COOKIE_NAME + "=" + (delimiter >= 0 ? valuePart.substring(0, delimiter) : valuePart);
    }

    /** Выбор фиксированного пресета владельцем; состояние сохраняется в БД. */
    protected void setScenario(String cookie, String preset) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(HttpHeaders.COOKIE, cookie);
        ResponseEntity<String> response = restTemplate.exchange("/management/api/scenario", HttpMethod.PUT,
                new HttpEntity<>("{\"scenario\":\"" + preset + "\"}", headers), String.class);
        assertThat(response.getStatusCode().value()).as("смена пресета на %s", preset).isEqualTo(200);
        assertThat(objectMapper.readTree(response.getBody()).get("activeScenario").asText()).isEqualTo(preset);
    }

    protected long countByBusinessTaskId(String table, UUID businessTaskId) {
        if ("external_task".equals(table)) {
            return jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM external_task WHERE business_task_id = ?", Long.class, businessTaskId);
        }
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM " + table + " t JOIN external_task et ON et.id = t.task_id "
                        + "WHERE et.business_task_id = ?", Long.class, businessTaskId);
    }

    protected <T> T taskField(UUID businessTaskId, String column, Class<T> type) {
        return jdbcTemplate.queryForObject(
                "SELECT " + column + " FROM external_task WHERE business_task_id = ?", type, businessTaskId);
    }

    /** Исход последней операции задания. */
    protected String latestOperationOutcome(UUID businessTaskId) {
        return jdbcTemplate.queryForObject(
                "SELECT io.outcome FROM incoming_operation io JOIN external_task t ON t.id = io.task_id "
                        + "WHERE t.business_task_id = ? ORDER BY io.id DESC LIMIT 1", String.class, businessTaskId);
    }
}
