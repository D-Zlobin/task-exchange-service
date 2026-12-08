package com.secreate.backend.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/**
 * Сервисная аутентификация технического callback эмулятора: запросы
 * POST /api/integration/results требуют заголовок X-Service-Token, сверяемый
 * постоянным по времени сравнением с локальным EMULATOR_SERVICE_TOKEN (тем же,
 * что использует исходящая доставка). Токен не привязан к браузерной сессии;
 * фильтр работает после сессионной аутентификации, поэтому валидный сервисный
 * токен определяет права внешнего сервиса, а неверный или отсутствующий токен
 * не получает доступ и не меняет никакое состояние: отказ выдаёт цепочка
 * авторизации (401 анониму, 403 внутренним ролям). Неверный токен никогда не
 * сохраняется и не попадает в ответ.
 *
 * Анонимное сообщение с отсутствующим или неверным токеном дополнительно
 * фиксируется в реестре входящих ошибок (класс UNAUTHENTICATED,
 * auth_passed = false) без тела, токена и заголовков — такое сообщение можно
 * только просмотреть и закрыть с причиной (domain §3, П09). Запрос с внутренней
 * сессией записью не становится: его отказ — вопрос роли, а не учётных данных
 * внешнего сервиса.
 */
@Component
public class ServiceTokenAuthFilter extends OncePerRequestFilter {

    static final String TOKEN_HEADER = "X-Service-Token";
    static final String EXTERNAL_SERVICE_PRINCIPAL = "external-service";
    static final String EXTERNAL_SERVICE_ROLE = "ROLE_EXTERNAL_SERVICE";
    static final String RESULTS_PATH = "/api/integration/results";

    private static final Logger log = LoggerFactory.getLogger(ServiceTokenAuthFilter.class);

    private final String expectedToken;
    private final ObjectProvider<UnauthenticatedCallbackRecorder> unauthenticatedRecorder;

    public ServiceTokenAuthFilter(
            @Value("${secreate.delivery.service-token:${EMULATOR_SERVICE_TOKEN:secreate-local-service-token}}")
            String expectedToken,
            ObjectProvider<UnauthenticatedCallbackRecorder> unauthenticatedRecorder) {
        this.expectedToken = expectedToken;
        this.unauthenticatedRecorder = unauthenticatedRecorder;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !("POST".equals(request.getMethod()) && RESULTS_PATH.equals(request.getRequestURI()));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String provided = request.getHeader(TOKEN_HEADER);
        if (provided != null && tokensMatch(provided)) {
            var authentication = new UsernamePasswordAuthenticationToken(
                    EXTERNAL_SERVICE_PRINCIPAL, null,
                    List.of(new SimpleGrantedAuthority(EXTERNAL_SERVICE_ROLE)));
            SecurityContextHolder.getContext().setAuthentication(authentication);
        } else {
            recordUnauthenticatedIfAnonymous();
        }
        chain.doFilter(request, response);
    }

    private void recordUnauthenticatedIfAnonymous() {
        var current = SecurityContextHolder.getContext().getAuthentication();
        if (current != null && !(current instanceof AnonymousAuthenticationToken)) {
            return;
        }
        try {
            unauthenticatedRecorder.ifAvailable(UnauthenticatedCallbackRecorder::recordUnauthenticatedCallback);
        } catch (RuntimeException failure) {
            // Недоступность реестра входящих ошибок не отменяет отказ в доступе.
            log.debug("Запись неаутентифицированного callback не сохранена", failure);
        }
    }

    private boolean tokensMatch(String provided) {
        return MessageDigest.isEqual(
                provided.getBytes(StandardCharsets.UTF_8),
                expectedToken.getBytes(StandardCharsets.UTF_8));
    }
}
