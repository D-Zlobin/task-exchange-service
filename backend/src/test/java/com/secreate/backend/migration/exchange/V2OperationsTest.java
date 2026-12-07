package com.secreate.backend.migration.exchange;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.UUID;

import static com.secreate.backend.migration.exchange.ExchangeTestSupport.assertSqlState;

/**
 * Поведенческие проверки delivery_operations на реальном PostgreSQL 16: уникальный
 * operation_id на каждую физическую отправку, уникальность (business_task_id, attempt_no),
 * триггеры SCHEDULER/MANUAL_RETRY с оператором ровно для ручного повтора, перечисление
 * классов ошибок и обязательный uuid correlation ID.
 */
class V2OperationsTest extends ExchangeMigrationTestBase {

    @Test
    void operationIdIsUniqueAcrossSends() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = ExchangeTestSupport.insertUser(c);
            UUID firstTask = ExchangeTestSupport.insertTask(c, initiator);
            UUID secondTask = ExchangeTestSupport.insertTask(c, initiator);

            UUID operationId = ExchangeTestSupport.insertDeliveryOperation(c, firstTask, 1, "SCHEDULER", null);
            ExchangeTestSupport.insertDeliveryOperation(c, firstTask, 2, "SCHEDULER", null);
            ExchangeTestSupport.insertDeliveryOperation(c, secondTask, 1, "SCHEDULER", null);

            assertSqlState("23505", () -> insertOperationWithId(c, operationId, secondTask));
        }
    }

    @Test
    void attemptNoIsUniquePerTask() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = ExchangeTestSupport.insertUser(c);
            UUID taskId = ExchangeTestSupport.insertTask(c, initiator);

            ExchangeTestSupport.insertDeliveryOperation(c, taskId, 1, "SCHEDULER", null);

            assertSqlState("23505",
                    () -> ExchangeTestSupport.insertDeliveryOperation(c, taskId, 1, "MANUAL_RETRY", initiator));
        }
    }

    @Test
    void operatorIsPresentExactlyForManualRetry() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = ExchangeTestSupport.insertUser(c);
            UUID taskId = ExchangeTestSupport.insertTask(c, initiator);

            assertSqlState("23514",
                    () -> ExchangeTestSupport.insertDeliveryOperation(c, taskId, 1, "MANUAL_RETRY", null));
            assertSqlState("23514",
                    () -> ExchangeTestSupport.insertDeliveryOperation(c, taskId, 2, "SCHEDULER", initiator));

            ExchangeTestSupport.insertDeliveryOperation(c, taskId, 3, "SCHEDULER", null);
            ExchangeTestSupport.insertDeliveryOperation(c, taskId, 4, "MANUAL_RETRY", initiator);
        }
    }

    @Test
    void manualRetryOperatorMustExist() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = ExchangeTestSupport.insertUser(c);
            UUID taskId = ExchangeTestSupport.insertTask(c, initiator);

            assertSqlState("23503",
                    () -> ExchangeTestSupport.insertDeliveryOperation(c, taskId, 1, "MANUAL_RETRY", UUID.randomUUID()));
        }
    }

    @Test
    void triggerIsRestrictedToContractValues() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = ExchangeTestSupport.insertUser(c);
            UUID taskId = ExchangeTestSupport.insertTask(c, initiator);

            assertSqlState("23514",
                    () -> ExchangeTestSupport.insertDeliveryOperation(c, taskId, 1, "AUTO", null));
        }
    }

    @Test
    void errorClassIsRestrictedToContractValues() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = ExchangeTestSupport.insertUser(c);
            UUID taskId = ExchangeTestSupport.insertTask(c, initiator);

            for (String errorClass : new String[]{"TEMPORARY_UNAVAILABLE", "TIMEOUT", "LOST_RESPONSE",
                    "TEMPORARY_REJECT", "PERMANENT_CONTENT_REJECT", "UNPARSEABLE_RESPONSE"}) {
                insertOperationWithErrorClass(c, ExchangeTestSupport.insertTask(c, initiator), errorClass);
            }

            assertSqlState("23514", () -> insertOperationWithErrorClass(c, taskId, "PERMANENT_UNKNOWN"));
        }
    }

    @Test
    void correlationIdIsMandatoryUuid() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = ExchangeTestSupport.insertUser(c);
            UUID taskId = ExchangeTestSupport.insertTask(c, initiator);

            assertSqlState("23502", () -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO delivery_operations (operation_id, business_task_id, attempt_no, trigger, "
                                + "sent_at, request_payload, correlation_id) "
                                + "VALUES (?, ?, 1, 'SCHEDULER', ?, '{}'::jsonb, NULL)")) {
                    ps.setObject(1, UUID.randomUUID());
                    ps.setObject(2, taskId);
                    ps.setObject(3, ExchangeTestSupport.BASE_TIME);
                    ps.executeUpdate();
                }
            });
            assertSqlState("22P02", () -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO delivery_operations (operation_id, business_task_id, attempt_no, trigger, "
                                + "sent_at, request_payload, correlation_id) "
                                + "VALUES (?, ?, 1, 'SCHEDULER', ?, '{}'::jsonb, 'not-a-uuid')")) {
                    ps.setObject(1, UUID.randomUUID());
                    ps.setObject(2, taskId);
                    ps.setObject(3, ExchangeTestSupport.BASE_TIME);
                    ps.executeUpdate();
                }
            });
        }
    }

    @Test
    void requestPayloadIsMandatory() throws Exception {
        try (Connection c = openConnection()) {
            UUID initiator = ExchangeTestSupport.insertUser(c);
            UUID taskId = ExchangeTestSupport.insertTask(c, initiator);

            assertSqlState("23502", () -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO delivery_operations (operation_id, business_task_id, attempt_no, trigger, "
                                + "sent_at, request_payload, correlation_id) "
                                + "VALUES (?, ?, 1, 'SCHEDULER', ?, NULL, ?)")) {
                    ps.setObject(1, UUID.randomUUID());
                    ps.setObject(2, taskId);
                    ps.setObject(3, ExchangeTestSupport.BASE_TIME);
                    ps.setObject(4, UUID.randomUUID());
                    ps.executeUpdate();
                }
            });
        }
    }

    private static void insertOperationWithId(Connection c, UUID operationId, UUID taskId) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO delivery_operations (operation_id, business_task_id, attempt_no, trigger, "
                        + "sent_at, request_payload, correlation_id) "
                        + "VALUES (?, ?, 1, 'SCHEDULER', ?, '{}'::jsonb, ?)")) {
            ps.setObject(1, operationId);
            ps.setObject(2, taskId);
            ps.setObject(3, ExchangeTestSupport.BASE_TIME);
            ps.setObject(4, UUID.randomUUID());
            ps.executeUpdate();
        }
    }

    private static void insertOperationWithErrorClass(Connection c, UUID taskId, String errorClass)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO delivery_operations (operation_id, business_task_id, attempt_no, trigger, "
                        + "sent_at, request_payload, error_class, correlation_id) "
                        + "VALUES (?, ?, 1, 'SCHEDULER', ?, '{}'::jsonb, ?, ?)")) {
            ps.setObject(1, UUID.randomUUID());
            ps.setObject(2, taskId);
            ps.setObject(3, ExchangeTestSupport.BASE_TIME);
            ps.setString(4, errorClass);
            ps.setObject(5, UUID.randomUUID());
            ps.executeUpdate();
        }
    }
}
