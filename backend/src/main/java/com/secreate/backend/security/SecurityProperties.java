package com.secreate.backend.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Параметры внутренней аутентификации (префикс secreate.security).
 */
@ConfigurationProperties("secreate.security")
public record SecurityProperties(

        /** Срок жизни серверной сессии; также Max-Age cookie SECREATE_SESSION. */
        @DefaultValue("PT8H") Duration sessionTtl,

        /** Атрибут Secure cookie; включается на контурах с TLS. */
        @DefaultValue("false") boolean cookieSecure,

        /** Имя cookie серверной сессии (контракт — SECREATE_SESSION). */
        @DefaultValue("SECREATE_SESSION") String cookieName) {
}
