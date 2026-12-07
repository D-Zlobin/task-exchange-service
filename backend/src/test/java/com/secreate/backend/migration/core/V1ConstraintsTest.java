package com.secreate.backend.migration.core;

import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Поведенческие проверки ограничений V1 на реальном PostgreSQL 16:
 * обязательность и длины полей, FK и самоссылка исправленной копии,
 * уникальность логина, область уникальности ключа создания и уникальность
 * ссылки на задание, типы UUID и timestamptz.
 */
class V1ConstraintsTest extends MigrationTestBase {

    private static final OffsetDateTime BASE_TIME = OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);

    @Test
    void usersLoginIsUnique() throws Exception {
        try (Connection c = openConnection()) {
            insertUser(c, uniqueLogin());

            String login = uniqueLogin();
            insertUser(c, login);
            assertSqlState("23505", () -> insertUser(c, login));
        }
    }

    @Test
    void usersRoleIsRestrictedToEnum() throws Exception {
        try (Connection c = openConnection()) {
            insertUser(c, uniqueLogin(), "INITIATOR");
            insertUser(c, uniqueLogin(), "OPERATOR");
            insertUser(c, uniqueLogin(), "MANAGER");

            assertSqlState("23514", () -> insertUser(c, uniqueLogin(), "ADMIN"));
        }
    }

    @Test
    void usersLoginLengthBounds() throws Exception {
        try (Connection c = openConnection()) {
            assertSqlState("23514", () -> insertUser(c, "", "INITIATOR"));
            assertSqlState("22001", () -> insertUser(c, "l".repeat(65), "INITIATOR"));

            insertUser(c, "l", "INITIATOR");
            insertUser(c, "l".repeat(64), "INITIATOR");
        }
    }

    @Test
    void tasksMandatoryFieldsAreNotNull() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, uniqueLogin());

            assertSqlState("23502", () -> insertTask(c, null, "title", "description", null, null));
            assertSqlState("23502", () -> insertTask(c, initiator, null, "description", null, null));
            assertSqlState("23502", () -> insertTask(c, initiator, "title", null, null, null));
            assertSqlState("23502", () -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO tasks (business_task_id, initiator_id, title, description, created_at) "
                                + "VALUES (?, ?, 'title', 'description', NULL)")) {
                    ps.setObject(1, UUID.randomUUID());
                    ps.setObject(2, initiator);
                    ps.executeUpdate();
                }
            });
        }
    }

    @Test
    void tasksTitleLengthBounds() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, uniqueLogin());

            assertSqlState("23514", () -> insertTask(c, initiator, "", "description", null, null));
            assertSqlState("22001", () -> insertTask(c, initiator, "t".repeat(256), "description", null, null));

            insertTask(c, initiator, "t".repeat(255), "description", null, null);
        }
    }

    @Test
    void tasksDescriptionLengthBounds() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, uniqueLogin());

            assertSqlState("23514", () -> insertTask(c, initiator, "title", "", null, null));
            assertSqlState("23514", () -> insertTask(c, initiator, "title", "d".repeat(4001), null, null));

            insertTask(c, initiator, "title", "d".repeat(4000), null, null);
        }
    }

    @Test
    void tasksInitiatorMustExist() throws Exception {
        try (Connection c = openConnection()) {
            assertSqlState("23503", () -> insertTask(c, UUID.randomUUID(), "title", "description", null, null));
        }
    }

    @Test
    void tasksOriginMustExist() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, uniqueLogin());

            assertSqlState("23503",
                    () -> insertTask(c, initiator, "title", "description", UUID.randomUUID(), null));
        }
    }

    @Test
    void tasksOriginMustNotReferenceItself() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, uniqueLogin());
            UUID taskId = UUID.randomUUID();

            assertSqlState("23514", () -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO tasks (business_task_id, initiator_id, title, description, origin_business_task_id, created_at) "
                                + "VALUES (?, ?, 'title', 'description', ?, ?)")) {
                    ps.setObject(1, taskId);
                    ps.setObject(2, initiator);
                    ps.setObject(3, taskId);
                    ps.setObject(4, BASE_TIME);
                    ps.executeUpdate();
                }
            });
        }
    }

    @Test
    void tasksCorrectedCopyChainIsAllowedWithoutTouchingOriginal() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, uniqueLogin());
            UUID originalId = insertTask(c, initiator, "original", "description", null, null);
            UUID copyId = insertTask(c, initiator, "copy", "description", originalId, null);
            insertTask(c, initiator, "copy-of-copy", "description", copyId, null);

            assertThat(originOf(c, originalId)).isNull();
            assertThat(originOf(c, copyId)).isEqualTo(originalId);
        }
    }

    @Test
    void tasksAcceptedAtNotBeforeCreated() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, uniqueLogin());
            OffsetDateTime createdAt = OffsetDateTime.of(2026, 3, 10, 12, 0, 0, 0, ZoneOffset.UTC);

            assertSqlState("23514",
                    () -> insertTaskWithAcceptedAt(c, initiator, createdAt, createdAt.minusSeconds(1)));

            insertTaskWithAcceptedAt(c, initiator, createdAt, createdAt);
            insertTaskWithAcceptedAt(c, initiator, createdAt, createdAt.plusHours(2));
            insertTask(c, initiator, "title", "description", null, null);
        }
    }

    @Test
    void creationKeysSameKeyAllowedForDifferentInitiators() throws Exception {
        try (Connection c = openConnection()) {
            UUID first = insertUser(c, uniqueLogin());
            UUID second = insertUser(c, uniqueLogin());

            insertCreationKey(c, first, "shared-key", validHash(), insertTask(c, first, "t1", "d", null, null));
            insertCreationKey(c, second, "shared-key", validHash(), insertTask(c, second, "t2", "d", null, null));

            assertThat(countCreationKeys(c, "shared-key")).isEqualTo(2);
        }
    }

    @Test
    void creationKeysDuplicateKeySameInitiatorRejected() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, uniqueLogin());
            insertCreationKey(c, initiator, "repeat-key", validHash(), insertTask(c, initiator, "t1", "d", null, null));

            assertSqlState("23505",
                    () -> insertCreationKey(c, initiator, "repeat-key", validHash(),
                            insertTask(c, initiator, "t2", "d", null, null)));
            assertThat(countCreationKeys(c, "repeat-key")).isEqualTo(1);
        }
    }

    @Test
    void creationKeysBusinessTaskIdIsUnique() throws Exception {
        try (Connection c = openConnection()) {
            UUID first = insertUser(c, uniqueLogin());
            UUID second = insertUser(c, uniqueLogin());
            UUID sharedTask = insertTask(c, first, "t", "d", null, null);

            insertCreationKey(c, first, "key-1", validHash(), sharedTask);
            assertSqlState("23505", () -> insertCreationKey(c, second, "key-2", validHash(), sharedTask));
        }
    }

    @Test
    void creationKeysReferencesMustExist() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, uniqueLogin());
            UUID task = insertTask(c, initiator, "t", "d", null, null);

            assertSqlState("23503",
                    () -> insertCreationKey(c, UUID.randomUUID(), "key-a", validHash(), task));
            assertSqlState("23503",
                    () -> insertCreationKey(c, initiator, "key-b", validHash(), UUID.randomUUID()));
        }
    }

    @Test
    void creationKeysKeyLengthBounds() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, uniqueLogin());

            assertSqlState("23514",
                    () -> insertCreationKey(c, initiator, "", validHash(),
                            insertTask(c, initiator, "t1", "d", null, null)));
            assertSqlState("22001",
                    () -> insertCreationKey(c, initiator, "k".repeat(256), validHash(),
                            insertTask(c, initiator, "t2", "d", null, null)));

            insertCreationKey(c, initiator, "k".repeat(255), validHash(),
                    insertTask(c, initiator, "t3", "d", null, null));
        }
    }

    @Test
    void creationKeysRequestHashMustBeSha256Hex() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, uniqueLogin());

            assertSqlState("23514",
                    () -> insertCreationKey(c, initiator, "key-not-hex", "xyz",
                            insertTask(c, initiator, "t1", "d", null, null)));
            assertSqlState("23514",
                    () -> insertCreationKey(c, initiator, "key-short", "a".repeat(63),
                            insertTask(c, initiator, "t2", "d", null, null)));
            assertSqlState("23514",
                    () -> insertCreationKey(c, initiator, "key-uppercase", "A".repeat(64),
                            insertTask(c, initiator, "t3", "d", null, null)));

            insertCreationKey(c, initiator, "key-valid", "0123456789abcdef".repeat(4),
                    insertTask(c, initiator, "t4", "d", null, null));
        }
    }

    @Test
    void identifiersRejectNonUuidValues() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, uniqueLogin());

            assertSqlState("22P02", () -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO tasks (business_task_id, initiator_id, title, description, created_at) "
                                + "VALUES ('not-a-uuid', ?, 'title', 'description', ?)")) {
                    ps.setObject(1, initiator);
                    ps.setObject(2, BASE_TIME);
                    ps.executeUpdate();
                }
            });
        }
    }

    @Test
    void timestampsStoredInUtc() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = insertUser(c, uniqueLogin());
            OffsetDateTime localCreatedAt = OffsetDateTime.of(2026, 6, 1, 10, 0, 0, 0, ZoneOffset.ofHours(3));
            UUID taskId = insertTask(c, initiator, "title", "description", null, localCreatedAt);

            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT created_at FROM tasks WHERE business_task_id = ?")) {
                ps.setObject(1, taskId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    OffsetDateTime stored = rs.getObject(1, OffsetDateTime.class);
                    assertThat(stored).isEqualTo(localCreatedAt.withOffsetSameInstant(ZoneOffset.UTC));
                }
            }
        }
    }

    private static void assertSqlState(String expectedSqlState, org.assertj.core.api.ThrowableAssert.ThrowingCallable callable) {
        assertThatThrownBy(callable)
                .isInstanceOf(PSQLException.class)
                .satisfies(e -> assertThat(((PSQLException) e).getSQLState()).isEqualTo(expectedSqlState));
    }

    private static String uniqueLogin() {
        return "login-" + UUID.randomUUID();
    }

    private static String validHash() {
        return "a".repeat(64);
    }

    private static UUID insertUser(Connection c, String login) throws SQLException {
        return insertUser(c, login, "INITIATOR");
    }

    private static UUID insertUser(Connection c, String login, String role) throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO users (id, login, password_hash, role, display_name, active, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            ps.setObject(1, id);
            ps.setString(2, login);
            ps.setString(3, "hash-of-" + login);
            ps.setString(4, role);
            ps.setString(5, "User " + login);
            ps.setBoolean(6, true);
            ps.setObject(7, BASE_TIME);
            ps.executeUpdate();
        }
        return id;
    }

    private static UUID insertTask(Connection c, UUID initiator, String title, String description,
                                   UUID originId, OffsetDateTime createdAt) throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO tasks (business_task_id, initiator_id, title, description, origin_business_task_id, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?)")) {
            ps.setObject(1, id);
            ps.setObject(2, initiator);
            ps.setString(3, title);
            ps.setString(4, description);
            ps.setObject(5, originId);
            ps.setObject(6, createdAt == null ? BASE_TIME : createdAt);
            ps.executeUpdate();
        }
        return id;
    }

    private static void insertTaskWithAcceptedAt(Connection c, UUID initiator, OffsetDateTime createdAt,
                                                 OffsetDateTime acceptedAt) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO tasks (business_task_id, initiator_id, title, description, accepted_at, created_at) "
                        + "VALUES (?, ?, 'title', 'description', ?, ?)")) {
            ps.setObject(1, UUID.randomUUID());
            ps.setObject(2, initiator);
            ps.setObject(3, acceptedAt);
            ps.setObject(4, createdAt);
            ps.executeUpdate();
        }
    }

    private static void insertCreationKey(Connection c, UUID initiator, String key, String requestHash,
                                          UUID taskId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO creation_keys (initiator_id, idempotency_key, request_hash, business_task_id, created_at) "
                        + "VALUES (?, ?, ?, ?, ?)")) {
            ps.setObject(1, initiator);
            ps.setString(2, key);
            ps.setString(3, requestHash);
            ps.setObject(4, taskId);
            ps.setObject(5, BASE_TIME);
            ps.executeUpdate();
        }
    }

    private static int countCreationKeys(Connection c, String key) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT count(*) FROM creation_keys WHERE idempotency_key = ?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getInt(1);
            }
        }
    }

    private static UUID originOf(Connection c, UUID taskId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT origin_business_task_id FROM tasks WHERE business_task_id = ?")) {
            ps.setObject(1, taskId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return (UUID) rs.getObject(1);
            }
        }
    }
}
