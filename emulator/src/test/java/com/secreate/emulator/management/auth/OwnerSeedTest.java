package com.secreate.emulator.management.auth;

import com.secreate.emulator.management.ManagementApiTestBase;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Демонстрационный seed владельца: единственная учётная запись с фиксированным
 * логином, хэш пароля — BCrypt от демонстрационного пароля, повторный запуск
 * миграций не создаёт дублей и не меняет запись.
 */
class OwnerSeedTest extends ManagementApiTestBase {

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    Flyway flyway;

    @Autowired
    PasswordEncoder passwordEncoder;

    @Test
    void seedCreatesExactlyOneActiveOwnerWithBcryptHash() {
        Map<String, Object> owner = jdbcTemplate.queryForMap(
                "SELECT login, password_hash, display_name, active FROM owner_account WHERE login = ?", "owner");

        String hash = (String) owner.get("password_hash");
        assertThat(hash)
                .startsWith("$2")
                .isNotEqualTo(OWNER_PASSWORD)
                .hasSizeGreaterThan(50);
        assertThat(passwordEncoder.matches(OWNER_PASSWORD, hash))
                .as("хэш seed-миграции соответствует демонстрационному паролю")
                .isTrue();
        assertThat(owner.get("active")).isEqualTo(Boolean.TRUE);
        assertThat((String) owner.get("display_name")).isNotBlank();

        Long totalOwners = jdbcTemplate.queryForObject("SELECT count(*) FROM owner_account", Long.class);
        assertThat(totalOwners).isEqualTo(1L);
    }

    @Test
    void repeatedMigrationDoesNotDuplicateOrChangeOwner() {
        MigrateResult result = flyway.migrate();
        assertThat(result.success).isTrue();
        assertThat(result.migrationsExecuted)
                .as("повторный запуск миграций не выполняет V3 заново")
                .isZero();
        flyway.validate();

        Long owners = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM owner_account WHERE login = ?", Long.class, "owner");
        assertThat(owners).isEqualTo(1L);
    }
}
