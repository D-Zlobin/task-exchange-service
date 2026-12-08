package com.secreate.backend.security;

/**
 * Точка записи неаутентифицированного технического callback в реестр входящих
 * ошибок (класс UNAUTHENTICATED, main-db §3.10, П09). Реализацию предоставляет
 * контур приёма результатов; фильтр сервисной аутентификации вызывает её для
 * анонимного запроса с отсутствующим или неверным X-Service-Token до отказа
 * цепочки авторизации. Тело сообщения, токен и заголовки аутентификации в
 * запись не попадают; бизнес-состояние не изменяется.
 */
@FunctionalInterface
public interface UnauthenticatedCallbackRecorder {

    void recordUnauthenticatedCallback();
}
