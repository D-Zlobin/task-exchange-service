package com.secreate.emulator.faults;

/**
 * Постоянный отказ валидации содержимого (422) до исполнения: пресет
 * PERMANENT_CONTENT_REJECTION. Операция уже зафиксирована во внешнем журнале
 * отдельной транзакцией; исключение возникает после её фиксации и только
 * определяет HTTP-ответ.
 */
public class PermanentContentRejectedException extends RuntimeException {

    public PermanentContentRejectedException() {
        super("Содержимое задания отклонено внешним сервисом");
    }
}
