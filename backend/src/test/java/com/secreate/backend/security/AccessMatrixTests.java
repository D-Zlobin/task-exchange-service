package com.secreate.backend.security;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Прямые запрещённые запросы каждой роли отклоняются 403 (ErrorResponse без
 * stack trace), разрешённые по матрице проходят авторизацию (статус не 401 и
 * не 403 — для ещё не реализованных endpoint это 404), анонимные — 401.
 * Проверяются также изоляция /management/api/ от внутренней сессии и
 * недоступность callback-пути внутренним ролям.
 */
class AccessMatrixTests extends SecurityTestBase {

    private static final String TASK_ID = "99999999-8888-7777-6666-555555555555";

    @Test
    void initiatorCannotCallOperatorManagerAndCallbackPaths() throws Exception {
        String token = login("initiator", "initiator-password");

        assertForbidden(get("/api/operator/tasks"), token);
        assertForbidden(get("/api/operator/tasks/" + TASK_ID), token);
        assertForbidden(get("/api/dashboard"), token);
        assertForbidden(get("/api/external-service/state"), token);
        assertForbidden(post("/api/integration/results"), token);
    }

    @Test
    void operatorCannotCreateOrReadInitiatorTasks() throws Exception {
        String token = login("operator", "operator-password");

        assertForbidden(get("/api/tasks"), token);
        assertForbidden(get("/api/tasks/" + TASK_ID), token);
        assertForbidden(get("/api/tasks/" + TASK_ID + "/history"), token);
        assertForbidden(post("/api/tasks"), token);
        assertForbidden(get("/api/dashboard"), token);
    }

    @Test
    void managerReadOnlyApartFromLogout() throws Exception {
        String token = login("manager", "manager-password");

        assertForbidden(post("/api/tasks"), token);
        assertForbidden(get("/api/operator/tasks"), token);
        assertForbidden(get("/api/operator/tasks/" + TASK_ID), token);
        assertForbidden(post("/api/operator/tasks/" + TASK_ID + "/retry"), token);
        assertForbidden(post("/api/operator/tasks/" + TASK_ID + "/manual-close"), token);
        assertForbidden(post("/api/operator/reconciliation/run"), token);
        assertForbidden(post("/api/operator/inbound-errors/" + TASK_ID + "/reprocess"), token);
        assertForbidden(post("/api/operator/inbound-errors/" + TASK_ID + "/resolve"), token);
        assertForbidden(post("/api/integration/results"), token);

        // Разрешённые GET из контракта и logout не блокируются матрицей.
        assertPassesAuthorization(get("/api/dashboard"), token);
        assertPassesAuthorization(get("/api/tasks"), token);
        assertPassesAuthorization(get("/api/operator/reconciliation/runs"), token);
        assertPassesAuthorization(get("/api/operator/inbound-errors"), token);
        assertPassesAuthorization(post("/api/auth/logout"), token);
    }

    @Test
    void allowedRolesPassAuthorizationOnContractReads() throws Exception {
        String initiator = login("initiator", "initiator-password");
        String operator = login("operator", "operator-password");

        assertPassesAuthorization(get("/api/tasks/" + TASK_ID), initiator);
        assertPassesAuthorization(get("/api/tasks/" + TASK_ID + "/history"), initiator);
        assertPassesAuthorization(post("/api/tasks"), initiator);
        assertPassesAuthorization(get("/api/operator/tasks"), operator);
        assertPassesAuthorization(get("/api/operator/tasks/" + TASK_ID + "/operations"), operator);
        assertPassesAuthorization(get("/api/external-service/tasks"), operator);
        assertPassesAuthorization(get("/api/reports/executions"), initiator);
    }

    @Test
    void internalSessionHasNoRightsOnManagementApi() throws Exception {
        String token = login("manager", "manager-password");

        assertForbidden(get("/management/api/me"), token);
        assertForbidden(get("/management/api/state"), token);
        assertUnauthorized(mockMvc.perform(get("/management/api/me")));
    }

    @Test
    void forbiddenBodyMatchesErrorResponseContract() throws Exception {
        String token = login("operator", "operator-password");

        String body = mockMvc.perform(post("/api/tasks").cookie(sessionCookie(token)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403))
                .andExpect(jsonPath("$.code").value("FORBIDDEN"))
                .andExpect(jsonPath("$.path").value("/api/tasks"))
                .andReturn().getResponse().getContentAsString();

        assertThat(body).doesNotContain("trace", "stackTrace", "Exception");
    }

    private void assertForbidden(org.springframework.test.web.servlet.RequestBuilder request, String token) throws Exception {
        mockMvc.perform(withSession(request, token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    private void assertPassesAuthorization(org.springframework.test.web.servlet.RequestBuilder request, String token) throws Exception {
        int statusCode = mockMvc.perform(withSession(request, token))
                .andReturn().getResponse().getStatus();
        assertThat(statusCode)
                .as("авторизация должна пропустить запрос (не 401/403), получено %s", statusCode)
                .isNotEqualTo(401)
                .isNotEqualTo(403);
    }

    private org.springframework.test.web.servlet.RequestBuilder withSession(
            org.springframework.test.web.servlet.RequestBuilder request, String token) {
        return request instanceof org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder builder
                ? builder.cookie(sessionCookie(token))
                : request;
    }
}
