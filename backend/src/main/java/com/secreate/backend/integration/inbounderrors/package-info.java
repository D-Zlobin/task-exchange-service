/**
 * Жизненный цикл входящих ошибок (WP-04-01): общий реестр и карточка
 * сохранённых callback-сообщений, повторная обработка через общий обработчик
 * результатов и ручное разрешение с причиной. Правила — docs/contracts/main-db.md
 * §3.10–§3.11, §6.6 и доменные правила «Ошибки входящих сообщений»; контракт
 * API — операции listInboundErrors, getInboundError, reprocessInboundError и
 * resolveInboundError основного OpenAPI. API оперирует только публичным
 * public_id (V6); внутренние bigint-ключи наружу не выходят.
 */
package com.secreate.backend.integration.inbounderrors;
