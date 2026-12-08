package com.secreate.backend.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * Аутентифицирует запросы по серверной сессии cookie SECREATE_SESSION: токен
 * cookie хэшируется (SHA-256) и ищется среди действующих записей user_sessions
 * с активным владельцем. Роль приходит только из БД. При недоступности БД или
 * отсутствии/просрочке сессии запрос остаётся анонимным (закрытый отказ),
 * защищённые пути отклоняются дальше по цепочке с 401.
 */
@Component
public class SessionAuthFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(SessionAuthFilter.class);
    private static final Duration LAST_SEEN_UPDATE_THRESHOLD = Duration.ofSeconds(60);

    private final SessionRepository sessions;
    private final SecurityProperties properties;

    SessionAuthFilter(SessionRepository sessions, SecurityProperties properties) {
        this.sessions = sessions;
        this.properties = properties;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String token = extractSessionToken(request);
        if (token != null) {
            authenticate(token);
        }
        // Контекст безопасности изолирован на запрос фреймворком
        // (SecurityContextHolderFilter очищает его по окончании цепочки).
        chain.doFilter(request, response);
    }

    private void authenticate(String token) {
        try {
            sessions.findActiveByTokenHash(Sha256.hex(token)).ifPresent(session -> {
                AuthenticatedUser principal = new AuthenticatedUser(
                        session.userId(), session.login(), session.displayName(), session.role(), session.sessionId());
                var authentication = new UsernamePasswordAuthenticationToken(
                        principal, null, List.of(new SimpleGrantedAuthority("ROLE_" + session.role().name())));
                SecurityContextHolder.getContext().setAuthentication(authentication);
                touchLastSeenIfStale(session);
            });
        } catch (DataAccessException e) {
            // БД недоступна: запрос остаётся анонимным, защищённые пути получат 401.
            log.debug("Сессия не разрешена из-за недоступности БД", e);
        }
    }

    private void touchLastSeenIfStale(SessionRepository.ActiveSession session) {
        OffsetDateTime threshold = OffsetDateTime.now().minus(LAST_SEEN_UPDATE_THRESHOLD);
        if (session.lastSeenAt().isBefore(threshold)) {
            sessions.touchLastSeen(session.sessionId(), OffsetDateTime.now());
        }
    }

    private String extractSessionToken(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (properties.cookieName().equals(cookie.getName())) {
                String value = cookie.getValue();
                return value == null || value.isBlank() ? null : value;
            }
        }
        return null;
    }
}
