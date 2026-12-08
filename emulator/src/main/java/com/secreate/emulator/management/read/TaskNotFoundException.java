package com.secreate.emulator.management.read;

import java.util.UUID;

/**
 * Внешнее задание с указанным businessTaskId отсутствует в журнале эмулятора:
 * read-only карточка отклоняется кодом 404 NOT_FOUND.
 */
public class TaskNotFoundException extends RuntimeException {

    private final transient UUID businessTaskId;

    public TaskNotFoundException(UUID businessTaskId) {
        super("Внешнее задание не найдено: " + businessTaskId);
        this.businessTaskId = businessTaskId;
    }

    public UUID businessTaskId() {
        return businessTaskId;
    }
}
