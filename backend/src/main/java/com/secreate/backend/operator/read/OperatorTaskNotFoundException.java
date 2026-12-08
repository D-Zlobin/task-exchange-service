package com.secreate.backend.operator.read;

import com.secreate.backend.task.command.api.ErrorCode;

/**
 * Задание с запрошенным business_task_id отсутствует (404). Согласованный
 * тип для WP-03-10: {@link OperatorTaskReadService#details(java.util.UUID)}
 * выбрасывает его для неизвестного идентификатора.
 */
public class OperatorTaskNotFoundException extends OperatorReadException {

    public OperatorTaskNotFoundException() {
        super(404, ErrorCode.NOT_FOUND, "Задание не найдено");
    }
}
