package com.secreate.backend.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;

/**
 * Фоновая очистка просроченных серверных сессий (владелец записи по main-db §3.2).
 * Отзыв конкретной сессии выполняется при выходе; здесь — удаление истёкших.
 */
@Component
class ExpiredSessionCleanup {

    private static final Logger log = LoggerFactory.getLogger(ExpiredSessionCleanup.class);

    private final SessionRepository sessions;

    ExpiredSessionCleanup(SessionRepository sessions) {
        this.sessions = sessions;
    }

    @Scheduled(initialDelayString = "PT1H", fixedDelayString = "PT1H")
    void deleteExpiredSessions() {
        try {
            int deleted = sessions.deleteExpired(OffsetDateTime.now());
            if (deleted > 0) {
                log.info("Удалено просроченных серверных сессий: {}", deleted);
            }
        } catch (Exception e) {
            log.warn("Очистка просроченных серверных сессий не выполнена", e);
        }
    }
}
