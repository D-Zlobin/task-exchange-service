package com.secreate.backend.security;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Нагрузочные демонстрационные учётные записи WP-07-01 (миграция V7):
 * ровно 14 инициаторов, 4 оператора и 2 руководителя с фиксированными UUID и
 * BCrypt-хэшами локальных demo-паролей; владелец внешнего сервиса сюда не
 * входит. Повторное применение seed-скрипта не плодит дублей (WP-07-01,
 * требование идемпотентной повторной подготовки).
 */
class LoadDemoUsersSeedTests extends SecurityTestBase {

    private static final List<String> INITIATORS = java.util.stream.IntStream.rangeClosed(1, 14)
            .mapToObj(i -> String.format("load-initiator-%02d", i)).toList();
    private static final List<String> OPERATORS = java.util.stream.IntStream.rangeClosed(1, 4)
            .mapToObj(i -> String.format("load-operator-%02d", i)).toList();
    private static final List<String> MANAGERS = java.util.stream.IntStream.rangeClosed(1, 2)
            .mapToObj(i -> String.format("load-manager-%02d", i)).toList();

    @Autowired
    DataSource dataSource;

    @Test
    void loadUsersSeededWithFixedIdsBcryptHashesAndRoles() {
        assertLoadUsers("первичный seed");
    }

    @Test
    void reapplyingLoadUsersSeedCreatesNoDuplicates() {
        var populator = new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V7__seed_load_demo_users.sql"));
        populator.execute(dataSource);

        assertLoadUsers("повторный seed");

        Long total = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM users WHERE login LIKE 'load-%'", Long.class);
        assertThat(total).isEqualTo(20L);
        List<Map<String, Object>> duplicates = jdbcTemplate.queryForList("""
                SELECT login, count(*) AS cnt FROM users
                WHERE login LIKE 'load-%' GROUP BY login HAVING count(*) > 1
                """);
        assertThat(duplicates).isEmpty();
    }

    private void assertLoadUsers(String context) {
        assertRoleAndPassword(INITIATORS, "INITIATOR", "load-initiator-password", 0x101, context);
        assertRoleAndPassword(OPERATORS, "OPERATOR", "load-operator-password", 0x201, context);
        assertRoleAndPassword(MANAGERS, "MANAGER", "load-manager-password", 0x301, context);

        Long owners = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM users WHERE role NOT IN ('INITIATOR', 'OPERATOR', 'MANAGER')",
                Long.class);
        assertThat(owners).as("сторонние роли отсутствуют (%s)", context).isZero();
    }

    private void assertRoleAndPassword(List<String> logins, String role, String password,
                                       int idBase, String context) {
        BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
        for (int i = 0; i < logins.size(); i++) {
            String login = logins.get(i);
            Map<String, Object> user = jdbcTemplate.queryForMap(
                    "SELECT id, role, password_hash, active FROM users WHERE login = ?", login);

            String expectedId = String.format("00000000-0000-0000-0000-%012x", idBase + i);
            assertThat(((UUID) user.get("id")).toString())
                    .as("id %s (%s)", login, context).isEqualTo(expectedId);
            assertThat(user.get("role")).as("роль %s (%s)", login, context).isEqualTo(role);
            assertThat(user.get("active")).isEqualTo(true);

            String hash = (String) user.get("password_hash");
            assertThat(hash).as("хэш %s (%s)", login, context)
                    .startsWith("$2")
                    .doesNotContain(password);
            assertThat(encoder.matches(password, hash))
                    .as("BCrypt сверка пароля %s (%s)", login, context)
                    .isTrue();
        }
    }
}
