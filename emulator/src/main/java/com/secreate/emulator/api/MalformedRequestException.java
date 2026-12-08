package com.secreate.emulator.api;

/**
 * Тело запроса не соответствует схеме SubmitExternalTaskRequest (400):
 * не JSON-объект, неизвестное поле, неверный JSON-тип или формат UUID.
 */
class MalformedRequestException extends RuntimeException {

    MalformedRequestException(String message) {
        super(message);
    }
}
