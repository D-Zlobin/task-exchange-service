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
 * Демонстрационный seed V4 повторяется без дублей: повторное применение
 * скрипта к рабочей БД сохраняет фиксированные UUID, не плодит пользователей
 * и оставляет пароли только в виде BCrypt-хэшей без открытых значений.
 */
class SeedReproducibilityTests extends SecurityTestBase {

    private static final Map<String, String> DEMO = Map.of(
            "initiator", "initiator-password",
            "operator", "operator-password",
            "manager", "manager-password");
    private static final Map<String, String> DEMO_IDS = Map.of(
            "initiator", "00000000-0000-0000-0000-000000000001",
            "operator", "00000000-0000-0000-0000-000000000002",
            "manager", "00000000-0000-0000-0000-000000000003");
    private static final Map<String, String> DEMO_ROLES = Map.of(
            "initiator", "INITIATOR",
            "operator", "OPERATOR",
            "manager", "MANAGER");

    @Autowired
    DataSource dataSource;

    @Test
    void demoUsersSeededWithFixedIdsBcryptHashesAndRoles() {
        assertDemoUsers("первичный seed");
    }

    @Test
    void reapplyingSeedMigrationCreatesNoDuplicates() {
        var populator = new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V4__seed_demo_users.sql"));
        populator.execute(dataSource);

        assertDemoUsers("повторный seed");

        List<Map<String, Object>> counts = jdbcTemplate.queryForList("""
                SELECT login, count(*) AS cnt
                FROM users
                WHERE login IN ('initiator', 'operator', 'manager')
                GROUP BY login
                """);
        assertThat(counts).hasSize(3);
        assertThat(counts).allSatisfy(row -> assertThat((Long) row.get("cnt")).isEqualTo(1L));
    }

    private void assertDemoUsers(String context) {
        for (var entry : DEMO.entrySet()) {
            Map<String, Object> user = jdbcTemplate.queryForMap(
                    "SELECT id, role, password_hash, active FROM users WHERE login = ?", entry.getKey());

            assertThat(((UUID) user.get("id")).toString())
                    .as("id %s (%s)", entry.getKey(), context)
                    .isEqualTo(DEMO_IDS.get(entry.getKey()));
            assertThat(user.get("role")).as("роль %s (%s)", entry.getKey(), context)
                    .isEqualTo(DEMO_ROLES.get(entry.getKey()));
            assertThat(user.get("active")).isEqualTo(true);

            String passwordHash = (String) user.get("password_hash");
            assertThat(passwordHash)
                    .as("хэш пароля %s (%s)", entry.getKey(), context)
                    .startsWith("$2")
                    .doesNotContain(entry.getValue(), "password");
            assertThat(new BCryptPasswordEncoder().matches(entry.getValue(), passwordHash))
                    .as("BCrypt сверка пароля %s (%s)", entry.getKey(), context)
                    .isTrue();
        }
    }
}
