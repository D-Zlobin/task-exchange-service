package com.secreate.backend.task.command.domain;

import com.secreate.backend.task.command.api.ErrorCode;
import com.secreate.backend.task.command.api.TaskCommandResult;
import com.secreate.backend.task.command.api.TaskCreateRequest;
import com.secreate.backend.task.command.api.TaskDetails;
import com.secreate.backend.task.command.persistence.TaskCommandRepository;
import com.secreate.backend.task.command.support.CanonicalRequestHasher;
import com.secreate.backend.task.command.support.TaskDetailsAssembler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * Создание заданий с внешней идемпотентностью. Одна транзакция на запрос:
 * advisory-блокировка (инициатор, ключ) сериализует параллельные повторы,
 * затем либо возвращается сохранённый результат повтора (тот же хэш полей),
 * либо отклоняется конфликт (другой хэш), либо атомарно сохраняются
 * задание, исходный элемент очереди PENDING_SEND, ключ создания и стартовые
 * события истории TASK_CREATED/QUEUED. Вызовов эмулятора нет: номер задания
 * не зависит от внешней доступности.
 */
public class TaskCommandService {

    private final TransactionTemplate transaction;
    private final TaskCommandRepository repository;
    private final TaskDetailsAssembler assembler;

    public TaskCommandService(PlatformTransactionManager transactionManager,
                              TaskCommandRepository repository,
                              TaskDetailsAssembler assembler) {
        this.transaction = new TransactionTemplate(transactionManager);
        this.repository = repository;
        this.assembler = assembler;
    }

    public TaskCommandResult createOrReplay(String initiatorLogin, String idempotencyKey,
                                            TaskCreateRequest request) {
        String requestHash = CanonicalRequestHasher.hash(request);
        return transaction.execute(status -> createOrReplayInTransaction(
                initiatorLogin, idempotencyKey, request, requestHash));
    }

    private TaskCommandResult createOrReplayInTransaction(String initiatorLogin, String idempotencyKey,
                                                          TaskCreateRequest request, String requestHash) {
        UUID initiatorId = repository.findUserIdByLogin(initiatorLogin)
                .orElseThrow(() -> new TaskCommandException(401, ErrorCode.UNAUTHORIZED,
                        "Пользователь инициатор не найден"));

        repository.acquireCreationLock(initiatorId, idempotencyKey);

        var existingKey = repository.findCreationKey(initiatorId, idempotencyKey);
        if (existingKey.isPresent()) {
            if (!existingKey.get().requestHash().equals(requestHash)) {
                throw new TaskCommandException(409, ErrorCode.IDEMPOTENCY_CONFLICT,
                        "Ключ идемпотентности уже использован с другими полями запроса");
            }
            return new TaskCommandResult(false, assembler.assemble(existingKey.get().businessTaskId()));
        }

        UUID originBusinessTaskId = resolveCorrectedCopyOrigin(request, initiatorId);

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        UUID businessTaskId = UUID.randomUUID();
        repository.insertTask(businessTaskId, initiatorId, request.title(), request.description(),
                originBusinessTaskId, now);
        repository.insertInitialQueueEntry(businessTaskId, now);
        repository.insertCreationKey(initiatorId, idempotencyKey, requestHash, businessTaskId, now);
        String createdDetail = originBusinessTaskId == null ? null
                : "{\"correctedFromTaskId\":\"" + originBusinessTaskId + "\"}";
        repository.insertHistoryEvent(businessTaskId, "TASK_CREATED", now, initiatorId, createdDetail);
        repository.insertHistoryEvent(businessTaskId, "QUEUED", now, initiatorId, null);

        return new TaskCommandResult(true, assembler.assemble(businessTaskId));
    }

    /**
     * Допустимый источник исправленной копии — только собственное задание
     * инициатора в ACTION_REQUIRED с постоянной ошибкой содержимого.
     * Несуществующее и чужое задание не различаются (404 без раскрытия).
     */
    private UUID resolveCorrectedCopyOrigin(TaskCreateRequest request, UUID initiatorId) {
        if (request.correctedFromTaskId() == null) {
            return null;
        }
        var origin = repository.findOriginTaskState(request.correctedFromTaskId())
                .orElseThrow(() -> correctedCopyNotFound());
        if (!origin.initiatorId().equals(initiatorId)) {
            throw correctedCopyNotFound();
        }
        boolean permanentContentError = "ACTION_REQUIRED".equals(origin.exchangeState())
                && "PERMANENT_CONTENT".equals(origin.lastErrorClass());
        if (!permanentContentError) {
            throw new TaskCommandException(409, ErrorCode.INVALID_STATE_TRANSITION,
                    "Исходное задание не находится в состоянии постоянной ошибки содержимого");
        }
        return request.correctedFromTaskId();
    }

    private TaskCommandException correctedCopyNotFound() {
        return new TaskCommandException(404, ErrorCode.NOT_FOUND, "Исходное задание не найдено");
    }
}
