package com.secreate.emulator.management.correctedresult;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.OffsetDateTime;

/**
 * Запрос на создание исправленного результата после явного разбора: новый
 * исход, payload успешного результата или понятное сообщение об ошибке
 * исполнения и явный occurredAt (он может быть раньше предыдущего сообщения,
 * чтобы воспроизвести задержанный результат). Структуру и условную
 * обязательность полей проверяет {@link CreateCorrectedResultRequestParser}.
 */
public record CreateCorrectedResultRequest(
        String outcome,
        JsonNode payload,
        String errorMessage,
        OffsetDateTime occurredAt) {

    static final String OUTCOME_SUCCESS = "SUCCESS";
    static final String OUTCOME_FAILURE = "FAILURE";
}