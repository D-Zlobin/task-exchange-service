package com.secreate.backend.dashboard;

import com.secreate.backend.task.command.api.ErrorCode;

/**
 * Ошибка чтения сводных показателей с HTTP-статусом и машинным кодом
 * единого ErrorResponse основного API.
 */
public class DashboardException extends RuntimeException {

    private final int status;
    private final ErrorCode code;

    public DashboardException(int status, ErrorCode code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public ErrorCode code() {
        return code;
    }
}
