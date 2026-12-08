package com.secreate.emulator.management.scenario;

/**
 * Тело PUT /management/api/scenario не соответствует схеме SetScenarioRequest:
 * не JSON-объект, лишние поля, отсутствует или некорректно поле scenario.
 * Ответ — 400 по схеме ErrorResponse управляющего контура.
 */
public class InvalidScenarioRequestException extends RuntimeException {

    public InvalidScenarioRequestException(String message) {
        super(message);
    }
}
