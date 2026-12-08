package com.secreate.backend.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Анонимные запросы к защищённым путям основного API (все пути и методы
 * контракта, включая ещё не реализованные endpoint) отклоняются 401 с
 * ErrorResponse без stack trace; health и вход остаются доступными.
 */
class AnonymousAccessTests extends SecurityTestBase {

    private static final String TASK_ID = "11111111-2222-3333-4444-555555555555";

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/me",
            "/api/tasks",
            "/api/tasks/" + TASK_ID,
            "/api/tasks/" + TASK_ID + "/history",
            "/api/reports/executions",
            "/api/reports/executions.csv",
            "/api/dashboard",
            "/api/operator/tasks",
            "/api/operator/tasks/" + TASK_ID,
            "/api/operator/tasks/" + TASK_ID + "/operations",
            "/api/operator/tasks/" + TASK_ID + "/results",
            "/api/operator/reconciliation/runs",
            "/api/operator/inbound-errors",
            "/api/operator/inbound-errors/" + TASK_ID,
            "/api/external-service/state",
            "/api/external-service/tasks",
            "/management/api/me"
    })
    void anonymousGetIsUnauthorized(String path) throws Exception {
        assertUnauthorized(mockMvc.perform(get(path)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/tasks",
            "/api/auth/logout",
            "/api/operator/tasks/" + TASK_ID + "/retry",
            "/api/operator/tasks/" + TASK_ID + "/manual-close",
            "/api/operator/reconciliation/run",
            "/api/operator/inbound-errors/" + TASK_ID + "/reprocess",
            "/api/operator/inbound-errors/" + TASK_ID + "/resolve",
            "/api/integration/results"
    })
    void anonymousPostIsUnauthorized(String path) throws Exception {
        assertUnauthorized(mockMvc.perform(post(path)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/tasks/" + TASK_ID,
            "/api/dashboard",
            "/api/me",
            "/api/operator/reconciliation/run",
            "/api/external-service/state"
    })
    void anonymousPutPatchDeleteIsUnauthorized(String path) throws Exception {
        // Неразрешённые изменяющие методы отклоняются до проверки существования
        // контроллера: аноним получает 401 из общего правила матрицы.
        assertUnauthorized(mockMvc.perform(put(path)));
        assertUnauthorized(mockMvc.perform(patch(path)));
        assertUnauthorized(mockMvc.perform(delete(path)));
    }

    @Test
    void anonymousCanReachHealthAndLoginOnly() throws Exception {
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk());

        // Вход разрешён анонимно; без тела приходит не 401, а 400 валидации.
        mockMvc.perform(post("/api/auth/login"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void unauthorizedBodyMatchesErrorResponseContract() throws Exception {
        String body = mockMvc.perform(get("/api/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.timestamp").exists())
                .andExpect(jsonPath("$.message").exists())
                .andExpect(jsonPath("$.path").value("/api/me"))
                .andReturn().getResponse().getContentAsString();

        assertThat(body).doesNotContain("trace", "stackTrace", "Exception");
    }
}
