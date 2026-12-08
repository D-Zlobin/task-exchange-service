package com.secreate.emulator.execution;

import com.secreate.emulator.api.SubmitExternalTaskRequest;
import com.secreate.emulator.faults.LostResponseDelayer;
import com.secreate.emulator.faults.PermanentContentRejectedException;
import com.secreate.emulator.faults.TemporaryServiceUnavailableException;
import org.springframework.stereotype.Service;

/**
 * Приём внешнего задания: транзакционные эффекты активного пресета выполняет
 * {@link TaskSubmissionProcessor} (все журнальные записи фиксируются одной
 * транзакцией), а этот сервис преобразует исход обработки во внешний ответ:
 * подтверждение приёма 202, удержание синхронного ответа пресета
 * LOST_RESPONSE_AFTER_EXECUTION (клиент получает таймаут уже после сохранения
 * исполнения и результата) либо HTTP-ошибку пресета (503/422) без отката
 * зафиксированных записей.
 */
@Service
public class TaskSubmissionService {

    private final TaskSubmissionProcessor processor;
    private final LostResponseDelayer lostResponseDelayer;

    public TaskSubmissionService(TaskSubmissionProcessor processor, LostResponseDelayer lostResponseDelayer) {
        this.processor = processor;
        this.lostResponseDelayer = lostResponseDelayer;
    }

    public SubmissionReceipt submit(SubmitExternalTaskRequest request) {
        SubmissionOutcome outcome = processor.process(request);
        return switch (outcome) {
            case ACCEPTED -> SubmissionReceipt.accepted(request.businessTaskId(), request.operationId());
            case ACCEPTED_RESPONSE_LOST -> {
                lostResponseDelayer.block();
                yield SubmissionReceipt.accepted(request.businessTaskId(), request.operationId());
            }
            case TEMPORARILY_UNAVAILABLE -> throw new TemporaryServiceUnavailableException();
            case PERMANENTLY_REJECTED -> throw new PermanentContentRejectedException();
        };
    }
}
