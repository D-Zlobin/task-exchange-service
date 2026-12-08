package com.secreate.emulator.management;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Общее окружение профильных проверок WP-02-03: полный контекст эмулятора
 * на случайном порту против реальной PostgreSQL 16 (Testcontainers) — только
 * собственная БД эмулятора, основное приложение не участвует.
 * Контейнер стартует один раз на JVM в static-блоке (тот же паттерн, что и в
 * RegressionTestBase): расширение @Testcontainers с static-полем в абстрактном
 * базовом классе пересоздаёт контейнер для каждого тестового класса, из-за чего
 * кэшированный контекст Spring теряет базу. Остановка — shutdown-хуком
 * ResourceReaper при завершении JVM.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = "CALLBACK_DISPATCH_ENABLED=false")
public abstract class ManagementApiTestBase {

    protected static final String SESSION_COOKIE_NAME = "EMULATOR_OWNER_SESSION";
    protected static final String OWNER_LOGIN = "owner";
    protected static final String OWNER_PASSWORD = "owner-password";

    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void emulatorDatabase(DynamicPropertyRegistry registry) {
        registry.add("EMULATOR_DB_URL", POSTGRES::getJdbcUrl);
        registry.add("EMULATOR_DB_USERNAME", POSTGRES::getUsername);
        registry.add("EMULATOR_DB_PASSWORD", POSTGRES::getPassword);
    }

    @Autowired
    protected TestRestTemplate restTemplate;

    protected ResponseEntity<String> login(String login, String password) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        String body = "{\"login\":\"" + login + "\",\"password\":\"" + password + "\"}";
        return restTemplate.postForEntity("/management/api/auth/login",
                new HttpEntity<>(body, headers), String.class);
    }

    protected ResponseEntity<String> login(String login, String password, String cookieHeader) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(HttpHeaders.COOKIE, cookieHeader);
        String body = "{\"login\":\"" + login + "\",\"password\":\"" + password + "\"}";
        return restTemplate.postForEntity("/management/api/auth/login",
                new HttpEntity<>(body, headers), String.class);
    }

    protected ResponseEntity<String> get(String path, String cookieHeader) {
        HttpHeaders headers = new HttpHeaders();
        if (cookieHeader != null) {
            headers.set(HttpHeaders.COOKIE, cookieHeader);
        }
        return restTemplate.exchange(path, org.springframework.http.HttpMethod.GET,
                new HttpEntity<>(headers), String.class);
    }

    protected ResponseEntity<String> post(String path, String cookieHeader) {
        HttpHeaders headers = new HttpHeaders();
        if (cookieHeader != null) {
            headers.set(HttpHeaders.COOKIE, cookieHeader);
        }
        return restTemplate.exchange(path, org.springframework.http.HttpMethod.POST,
                new HttpEntity<>(headers), String.class);
    }

    /** Значение (id) сессии из Set-Cookie ответа. */
    protected static String sessionCookieValue(ResponseEntity<?> response) {
        List<String> setCookies = response.getHeaders().get(HttpHeaders.SET_COOKIE);
        assertThat(setCookies).as("Set-Cookie заголовки").isNotNull();
        String cookie = setCookies.stream()
                .filter(value -> value.startsWith(SESSION_COOKIE_NAME + "="))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Нет Set-Cookie " + SESSION_COOKIE_NAME));
        String valuePart = cookie.substring((SESSION_COOKIE_NAME + "=").length());
        int delimiter = valuePart.indexOf(';');
        return delimiter >= 0 ? valuePart.substring(0, delimiter) : valuePart;
    }

    /** Полный Set-Cookie заголовок сессии (для проверки атрибутов). */
    protected static String sessionSetCookie(ResponseEntity<?> response) {
        List<String> setCookies = response.getHeaders().get(HttpHeaders.SET_COOKIE);
        assertThat(setCookies).isNotNull();
        return setCookies.stream()
                .filter(value -> value.startsWith(SESSION_COOKIE_NAME + "="))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Нет Set-Cookie " + SESSION_COOKIE_NAME));
    }

    protected static boolean hasSessionSetCookie(ResponseEntity<?> response) {
        List<String> setCookies = response.getHeaders().get(HttpHeaders.SET_COOKIE);
        return setCookies != null && setCookies.stream()
                .anyMatch(value -> value.startsWith(SESSION_COOKIE_NAME + "="));
    }

    protected static void assertNoStackTrace(String body) {
        assertThat(body)
                .doesNotContain("\"trace\"")
                .doesNotContain("Exception")
                .doesNotContain("at com.secreate");
    }
}
