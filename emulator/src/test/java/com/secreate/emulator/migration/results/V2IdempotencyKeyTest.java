package com.secreate.emulator.migration.results;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class V2IdempotencyKeyTest extends ResultsMigrationTestBase {

    @Test
    void keyIsUniqueWithinEndpointAndOwnerScope() throws Exception {
        long firstOwner = insertOwnerAccount("owner-1");
        long secondOwner = insertOwnerAccount("owner-2");
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        InsertedResult result = insertResult(taskId, null, "CORRECTED", "SUCCESS",
                "AUTOMATIC", "PENDING", "NORMAL", "{}", null, firstOwner);
        long commandId = insertDeliveryCommand("MANUAL", "[]", firstOwner, "NORMAL");

        insertIdempotencyKey("RESULT_CREATE", "double-click", firstOwner, result.seq(), null);
        insertIdempotencyKey("RESULT_CREATE", "double-click", secondOwner, result.seq(), null);
        insertIdempotencyKey("RESULT_RELEASE", "double-click", firstOwner, null, commandId);

        assertSqlState("23505", () -> insertIdempotencyKey("RESULT_CREATE", "double-click",
                firstOwner, result.seq(), null));
        assertSqlState("23505", () -> insertIdempotencyKey("RESULT_RELEASE", "double-click",
                firstOwner, null, commandId));
        assertThat(countRows("idempotency_key")).isEqualTo(3);
    }

    @Test
    void keyLengthIsChecked() throws Exception {
        long ownerId = insertOwnerAccount("owner-1");
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        InsertedResult result = insertResult(taskId, null, "CORRECTED", "SUCCESS",
                "AUTOMATIC", "PENDING", "NORMAL", "{}", null, ownerId);

        insertIdempotencyKey("RESULT_CREATE", "x".repeat(255), ownerId, result.seq(), null);
        insertIdempotencyKey("RESULT_CREATE", "k", ownerId, result.seq(), null);
        assertSqlState("22001", () -> insertIdempotencyKey("RESULT_CREATE", "x".repeat(256),
                ownerId, result.seq(), null));
        assertSqlState("23514", () -> insertIdempotencyKey("RESULT_CREATE", "",
                ownerId, result.seq(), null));
    }

    @Test
    void endpointAcceptsOnlyResultCreateAndResultRelease() throws Exception {
        long ownerId = insertOwnerAccount("owner-1");
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        InsertedResult result = insertResult(taskId, null, "CORRECTED", "SUCCESS",
                "AUTOMATIC", "PENDING", "NORMAL", "{}", null, ownerId);

        assertSqlState("23514", () -> insertIdempotencyKey("SCENARIO_SET", "key-1",
                ownerId, result.seq(), null));
        assertSqlState("23514", () -> insertIdempotencyKey("RESULT_DELIVERY", "key-2",
                ownerId, result.seq(), null));
    }

    @Test
    void exactlyOneCreatedReferenceIsRequiredPerEndpoint() throws Exception {
        long ownerId = insertOwnerAccount("owner-1");
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        InsertedResult result = insertResult(taskId, null, "CORRECTED", "SUCCESS",
                "AUTOMATIC", "PENDING", "NORMAL", "{}", null, ownerId);
        long commandId = insertDeliveryCommand("MANUAL", "[]", ownerId, "NORMAL");

        insertIdempotencyKey("RESULT_CREATE", "create-1", ownerId, result.seq(), null);
        insertIdempotencyKey("RESULT_RELEASE", "release-1", ownerId, null, commandId);

        assertSqlState("23514", () -> insertIdempotencyKey("RESULT_CREATE", "create-2",
                ownerId, null, null));
        assertSqlState("23514", () -> insertIdempotencyKey("RESULT_CREATE", "create-3",
                ownerId, result.seq(), commandId));
        assertSqlState("23514", () -> insertIdempotencyKey("RESULT_RELEASE", "release-2",
                ownerId, null, null));
        assertSqlState("23514", () -> insertIdempotencyKey("RESULT_RELEASE", "release-3",
                ownerId, result.seq(), commandId));
    }

    @Test
    void foreignKeysAreEnforced() throws Exception {
        long ownerId = insertOwnerAccount("owner-1");
        long taskId = insertTask("EXECUTION_SUCCEEDED");
        InsertedResult result = insertResult(taskId, null, "CORRECTED", "SUCCESS",
                "AUTOMATIC", "PENDING", "NORMAL", "{}", null, ownerId);
        long commandId = insertDeliveryCommand("MANUAL", "[]", ownerId, "NORMAL");

        assertSqlState("23503", () -> insertIdempotencyKey("RESULT_CREATE", "owner-missing",
                999_999L, result.seq(), null));
        assertSqlState("23503", () -> insertIdempotencyKey("RESULT_CREATE", "result-missing",
                ownerId, 999_999L, null));
        assertSqlState("23503", () -> insertIdempotencyKey("RESULT_RELEASE", "command-missing",
                ownerId, null, 999_999L));
    }
}
