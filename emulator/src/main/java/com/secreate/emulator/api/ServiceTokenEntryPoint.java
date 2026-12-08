package com.secreate.emulator.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Единый JSON-ответ 401 внешнего контура: применяется и фильтром сервисного
 * токена, и цепочкой безопасности при отсутствии аутентификации.
 */
public class ServiceTokenEntryPoint implements AuthenticationEntryPoint {

    private final ObjectMapper objectMapper;

    public ServiceTokenEntryPoint(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response,
                         AuthenticationException authException) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        objectMapper.writeValue(response.getWriter(), ErrorResponse.of(
                HttpServletResponse.SC_UNAUTHORIZED,
                "UNAUTHORIZED",
                "Отсутствует или неверен сервисный токен X-Service-Token",
                request.getRequestURI()));
    }
}
