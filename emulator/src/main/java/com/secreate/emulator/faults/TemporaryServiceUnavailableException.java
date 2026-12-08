package com.secreate.emulator.faults;

/**
 * Временная ошибка внешнего сервиса (503): пресеты UNAVAILABLE и
 * THREE_TEMPORARY_FAILURES. Операция уже зафиксирована во внешнем журнале
 * отдельной транзакцией; исключение возникает после её фиксации и только
 * определяет HTTP-ответ.
 */
public class TemporaryServiceUnavailableException extends RuntimeException {

    public TemporaryServiceUnavailableException() {
        super("Внешний сервис временно недоступен");
    }
}
