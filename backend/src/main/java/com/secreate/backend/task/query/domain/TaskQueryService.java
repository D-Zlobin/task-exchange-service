package com.secreate.backend.task.query.domain;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.secreate.backend.task.command.api.ErrorCode;
import com.secreate.backend.task.command.api.FieldError;
import com.secreate.backend.task.command.api.TaskDetails;
import com.secreate.backend.task.query.api.ExchangeState;
import com.secreate.backend.task.query.api.HistoryEntry;
import com.secreate.backend.task.query.api.HistoryPage;
import com.secreate.backend.task.query.api.TaskListItem;
import com.secreate.backend.task.query.api.TaskPage;
import com.secreate.backend.task.query.persistence.TaskQueryRepository;
import com.secreate.backend.task.query.persistence.TaskQueryRepository.HistoryRow;
import com.secreate.backend.task.query.persistence.TaskQueryRepository.ListPage;
import com.secreate.backend.task.query.persistence.TaskQueryRepository.TaskFactRow;
import com.secreate.backend.task.query.persistence.TaskQueryRepository.TaskListCriteria;
import com.secreate.backend.task.query.persistence.TaskQueryRepository.TaskListRow;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Read API собственных заданий и пользовательской истории: валидация
 * параметров (неверные фильтры — 400 с fieldErrors), раздельные представления
 * инициатора (только свои данные, scope=mine принудительно, без технических
 * полей) и руководителя (общий реестр, чтение). Чужой идентификатор задания
 * не раскрывается: карточка и история чужого задания возвращают 404.
 */
public class TaskQueryService {

    private static final String REQUIRED_ACTION_MESSAGE =
            "Требуется исправленная копия: внешний сервис отклонил содержимое задания.";
    private static final int DEFAULT_PAGE = 0;
    private static final int DEFAULT_SIZE = 20;
    private static final int MAX_SIZE = 100;

    private final TaskQueryRepository repository;
    private final HistoryProjector historyProjector = new HistoryProjector();
    private final JsonMapper json = JsonMapper.builder().build();

    public TaskQueryService(TaskQueryRepository repository) {
        this.repository = repository;
    }

    public TaskPage list(String initiatorLogin, boolean managerView, Map<String, String> params) {
        PageRequest pageRequest = parsePageRequest(params);
        OffsetDateTime from = managerView ? dateTimeParam(params, "from") : null;
        OffsetDateTime to = managerView ? dateTimeParam(params, "to") : null;
        if (from != null && to != null && from.isAfter(to)) {
            throw new TaskQueryException(400, ErrorCode.VALIDATION_ERROR,
                    "Ошибка валидации запроса",
                    List.of(new FieldError("from", "Нижняя граница периода не должна быть позже верхней")));
        }
        TaskListCriteria criteria = new TaskListCriteria(
                managerView,
                initiatorLogin,
                queryParam(params, "query", 255),
                statusParam(params),
                managerView ? queryParam(params, "initiator", 64) : null,
                managerView ? enumParam(params, "exchangeState", ExchangeState.class) : null,
                managerView ? enumParam(params, "actualOutcome", TaskDetails.ActualResult.ActualOutcome.class) : null,
                from,
                to,
                pageRequest.ascending(),
                pageRequest.page(),
                pageRequest.size());
        ListPage<TaskListRow> result = repository.list(criteria);
        List<TaskListItem> content = result.content().stream()
                .map(row -> toListItem(row, managerView))
                .toList();
        return new TaskPage(pageRequest.page(), pageRequest.size(), result.totalElements(),
                totalPages(result.totalElements(), pageRequest.size()), content);
    }

    public TaskDetails details(String initiatorLogin, boolean managerView, String rawTaskId) {
        UUID businessTaskId = parseTaskId(rawTaskId);
        TaskFactRow row = repository.findTaskFacts(businessTaskId)
                .orElseThrow(() -> notFound());
        if (!managerView && !row.initiatorLogin().equals(initiatorLogin)) {
            throw notFound();
        }
        return toDetails(row);
    }

    public HistoryPage history(String initiatorLogin, boolean managerView,
                               String rawTaskId, Map<String, String> params) {
        UUID businessTaskId = parseTaskId(rawTaskId);
        TaskFactRow row = repository.findTaskFacts(businessTaskId)
                .orElseThrow(() -> notFound());
        if (!managerView && !row.initiatorLogin().equals(initiatorLogin)) {
            throw notFound();
        }
        PageRequest pageRequest = parsePageRequest(params);
        ListPage<HistoryRow> result = repository.history(
                businessTaskId, managerView, pageRequest.ascending(), pageRequest.page(), pageRequest.size());
        List<HistoryEntry> content = result.content().stream()
                .flatMap(historyRow -> historyProjector.project(historyRow).stream())
                .toList();
        return new HistoryPage(pageRequest.page(), pageRequest.size(), result.totalElements(),
                totalPages(result.totalElements(), pageRequest.size()), content);
    }

    private TaskListItem toListItem(TaskListRow row, boolean managerView) {
        return new TaskListItem(
                row.businessTaskId(),
                row.title(),
                row.createdAt(),
                row.initiatorLogin(),
                TaskDetails.UserStatus.valueOf(row.userStatus()),
                managerView && row.exchangeState() != null ? ExchangeState.valueOf(row.exchangeState()) : null,
                managerView && row.actualOutcome() != null
                        ? TaskDetails.ActualResult.ActualOutcome.valueOf(row.actualOutcome()) : null,
                row.originBusinessTaskId());
    }

    private TaskDetails toDetails(TaskFactRow row) {
        boolean permanentlyRejected = "ACTION_REQUIRED".equals(row.exchangeState())
                && "PERMANENT_CONTENT".equals(row.lastErrorClass());
        TaskDetails.RequiredAction requiredAction = permanentlyRejected
                ? new TaskDetails.RequiredAction(
                TaskDetails.RequiredAction.RequiredActionType.CORRECTED_COPY_REQUIRED, REQUIRED_ACTION_MESSAGE)
                : new TaskDetails.RequiredAction(TaskDetails.RequiredAction.RequiredActionType.NONE, null);
        TaskDetails.ActualResult actualResult;
        if (row.resultOutcome() == null) {
            actualResult = new TaskDetails.ActualResult(
                    TaskDetails.ActualResult.ActualOutcome.NOT_CONFIRMED, null, null);
        } else if ("SUCCESS".equals(row.resultOutcome())) {
            actualResult = new TaskDetails.ActualResult(
                    TaskDetails.ActualResult.ActualOutcome.SUCCESS, parsePayload(row.resultPayload()), null);
        } else {
            actualResult = new TaskDetails.ActualResult(
                    TaskDetails.ActualResult.ActualOutcome.FAILURE, null, row.resultError());
        }
        TaskDetails.ManualClose manualClose = row.closeReason() == null ? null
                : new TaskDetails.ManualClose(row.closeByLogin(), row.closeClosedAt(), row.closeReason());
        return new TaskDetails(
                row.businessTaskId(),
                row.title(),
                row.description(),
                row.createdAt(),
                row.initiatorLogin(),
                row.originBusinessTaskId(),
                TaskDetails.UserStatus.valueOf(row.userStatus()),
                new TaskDetails.Acceptance(row.acceptedAt() != null, row.acceptedAt()),
                requiredAction,
                actualResult,
                manualClose);
    }

    private JsonNode parsePayload(String payloadJson) {
        if (payloadJson == null) {
            return null;
        }
        try {
            return json.readTree(payloadJson);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private UUID parseTaskId(String rawTaskId) {
        try {
            return UUID.fromString(rawTaskId);
        } catch (IllegalArgumentException e) {
            throw new TaskQueryException(400, ErrorCode.VALIDATION_ERROR,
                    "Ошибка валидации запроса",
                    List.of(new FieldError("id", "Идентификатор задания должен быть UUID")));
        }
    }

    private TaskQueryException notFound() {
        return new TaskQueryException(404, ErrorCode.NOT_FOUND, "Задание не найдено");
    }

    private PageRequest parsePageRequest(Map<String, String> params) {
        List<FieldError> errors = new ArrayList<>();
        int page = DEFAULT_PAGE;
        int size = DEFAULT_SIZE;
        boolean ascending = false;
        String rawPage = param(params, "page");
        if (rawPage != null) {
            Integer parsed = tryParseInt(rawPage);
            if (parsed == null || parsed < 0) {
                errors.add(new FieldError("page", "Номер страницы должен быть неотрицательным целым числом"));
            } else {
                page = parsed;
            }
        }
        String rawSize = param(params, "size");
        if (rawSize != null) {
            Integer parsed = tryParseInt(rawSize);
            if (parsed == null || parsed < 1 || parsed > MAX_SIZE) {
                errors.add(new FieldError("size", "Размер страницы должен быть целым числом от 1 до " + MAX_SIZE));
            } else {
                size = parsed;
            }
        }
        String rawSort = param(params, "sort");
        if (rawSort != null) {
            if (rawSort.matches("^createdAt,(asc|desc)$")) {
                ascending = rawSort.endsWith("asc");
            } else {
                errors.add(new FieldError("sort", "Допустимая сортировка: createdAt,asc или createdAt,desc"));
            }
        }
        if (!errors.isEmpty()) {
            throw new TaskQueryException(400, ErrorCode.VALIDATION_ERROR,
                    "Ошибка валидации запроса", errors);
        }
        return new PageRequest(page, size, ascending);
    }

    private String queryParam(Map<String, String> params, String name, int maxLength) {
        String value = param(params, name);
        if (value != null && value.length() > maxLength) {
            throw new TaskQueryException(400, ErrorCode.VALIDATION_ERROR,
                    "Ошибка валидации запроса",
                    List.of(new FieldError(name, "Длина параметра не должна превышать " + maxLength)));
        }
        return value;
    }

    private String statusParam(Map<String, String> params) {
        String value = param(params, "status");
        if (value == null) {
            return null;
        }
        try {
            return TaskDetails.UserStatus.valueOf(value).name();
        } catch (IllegalArgumentException e) {
            throw invalidEnum("status", value);
        }
    }

    private <E extends Enum<E>> String enumParam(Map<String, String> params, String name, Class<E> type) {
        String value = param(params, name);
        if (value == null) {
            return null;
        }
        try {
            return Enum.valueOf(type, value).name();
        } catch (IllegalArgumentException e) {
            throw invalidEnum(name, value);
        }
    }

    private OffsetDateTime dateTimeParam(Map<String, String> params, String name) {
        String value = param(params, name);
        if (value == null) {
            return null;
        }
        try {
            return OffsetDateTime.parse(value);
        } catch (DateTimeParseException e) {
            throw new TaskQueryException(400, ErrorCode.VALIDATION_ERROR,
                    "Ошибка валидации запроса",
                    List.of(new FieldError(name, "Параметр должен быть временем в формате ISO-8601")));
        }
    }

    private TaskQueryException invalidEnum(String name, String value) {
        return new TaskQueryException(400, ErrorCode.VALIDATION_ERROR,
                "Ошибка валидации запроса",
                List.of(new FieldError(name, "Недопустимое значение: " + value)));
    }

    private Integer tryParseInt(String value) {
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String param(Map<String, String> params, String name) {
        String value = params.get(name);
        return value == null || value.isBlank() ? null : value;
    }

    private int totalPages(long totalElements, int size) {
        return size == 0 ? 0 : (int) Math.min(Integer.MAX_VALUE, (totalElements + size - 1) / size);
    }

    private record PageRequest(int page, int size, boolean ascending) {
    }
}
