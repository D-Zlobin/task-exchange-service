package com.secreate.emulator.management.security;

import com.secreate.emulator.management.auth.ErrorResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 401 в формате ErrorResponse для управляющего API консоли владельца.
 * Фильтры не проходят через @ControllerAdvice, поэтому тело пишется здесь.
 */
@Component
public class ManagementAuthenticationEntryPoint implements AuthenticationEntryPoint {

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response,
                         AuthenticationException authException) throws IOException {
        ErrorResponse body = ErrorResponse.of(request, HttpServletResponse.SC_UNAUTHORIZED,
                "UNAUTHORIZED", "Требуется серверная сессия владельца");
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(ManagementErrorJson.write(body));
    }
}
