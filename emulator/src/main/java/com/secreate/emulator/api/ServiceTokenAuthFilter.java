package com.secreate.emulator.api;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.authentication.preauth.PreAuthenticatedAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/**
 * Сервисная аутентификация внешнего контура: каждый запрос /external-api/
 * требует заголовок X-Service-Token, сверяемый с EMULATOR_SERVICE_TOKEN
 * постоянным по времени сравнением. Токен не привязан к браузерной сессии
 * и пользовательским ролям основного приложения.
 */
public class ServiceTokenAuthFilter extends OncePerRequestFilter {

    static final String TOKEN_HEADER = "X-Service-Token";

    private final String expectedToken;
    private final AuthenticationEntryPoint entryPoint;

    public ServiceTokenAuthFilter(String expectedToken, AuthenticationEntryPoint entryPoint) {
        this.expectedToken = expectedToken;
        this.entryPoint = entryPoint;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String provided = request.getHeader(TOKEN_HEADER);
        if (provided == null || !MessageDigest.isEqual(
                provided.getBytes(StandardCharsets.UTF_8), expectedToken.getBytes(StandardCharsets.UTF_8))) {
            SecurityContextHolder.clearContext();
            entryPoint.commence(request, response,
                    new BadCredentialsException("Неверный или отсутствующий сервисный токен"));
            return;
        }
        SecurityContextHolder.getContext().setAuthentication(new PreAuthenticatedAuthenticationToken(
                "external-service", null, List.of(new SimpleGrantedAuthority("ROLE_SERVICE"))));
        filterChain.doFilter(request, response);
    }
}
