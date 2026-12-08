package com.secreate.backend.operator.read;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.secreate.backend.operator.read.DeliveryOperation.OperationOutcome;
import com.secreate.backend.operator.read.InboundResult.ResultChannel;
import com.secreate.backend.operator.read.InboundResult.ResultOutcome;
import com.secreate.backend.operator.read.OperatorTaskDetails.ManualClose;
import com.secreate.backend.operator.read.persistence.OperatorTaskReadRepository;
import com.secreate.backend.operator.read.persistence.OperatorTaskReadRepository.ListPage;
import com.secreate.backend.operator.read.persistence.OperatorTaskReadRepository.OperationRow;
import com.secreate.backend.operator.read.persistence.OperatorTaskReadRepository.RegistryCriteria;
import com.secreate.backend.operator.read.persistence.OperatorTaskReadRepository.RegistryRow;
import com.secreate.backend.operator.read.persistence.OperatorTaskReadRepository.ResultRow;
import com.secreate.backend.operator.read.persistence.OperatorTaskReadRepository.TaskCardRow;
import com.secreate.backend.task.command.api.ErrorCode;
import com.secreate.backend.task.command.api.FieldError;
import com.secreate.backend.task.query.api.ExchangeState;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Read API технического реестра и истории оператора: общий реестр с
 * фильтрами и whitelist-сортировкой, техническая карточка, журнал операций
 * доставки и хронология входящих результатов в порядке получения. Оператор
 * видит все задания, но не изменяет исходные бизнес-поля; ответы не содержат
 * технических секретов и stack trace. Метод {@link #details(UUID)} — согласованная
 * проекция карточки, которую WP-03-10 возвращает из retry/manual-close.
 */
public class OperatorTaskReadService {

    private static final int DEFAULT_PAGE = 0;
    private static final int DEFAULT_SIZE = 20;
    private static final int MAX_SIZE = 100;
    private static final int MAX_QUERY_LENGTH = 255;
    private static final int MAX_INITIATOR_LENGTH = 64;

    /** Whitelist сортировки реестра: контрактное поле → выражение колонки. */
    private static final Map<String, SortColumn> REGISTRY_SORT_COLUMNS = new LinkedHashMap<>();
    /** Whitelist сортировки журнала операций (первое поле — по умолчанию). */
    private static final Map<String, SortColumn> OPERATION_SORT_COLUMNS = new LinkedHashMap<>();

    static {
        REGISTRY_SORT_COLUMNS.put("createdAt", new SortColumn("t.created_at", false));
        REGISTRY_SORT_COLUMNS.put("nextAttemptAt", new SortColumn("q.next_attempt_at", true));
        REGISTRY_SORT_COLUMNS.put("attemptCount", new SortColumn("q.attempt_count", false));
        OPERATION_SORT_COLUMNS.put("startedAt", new SortColumn("sent_at", false));
    }

    private final OperatorTaskReadRepository repository;
    private final JsonMapper json = JsonMapper.builder().build();

    public OperatorTaskReadService(OperatorTaskReadRepository repository) {
        this.repository = repository;
    }

    /** Общий реестр и очередь проблем оператора с фильтрами и пагинацией. */
    public OperatorTaskPage list(Map<String, String> params) {
        PageRequest pageRequest = parsePageRequest(params, REGISTRY_SORT_COLUMNS, "createdAt");
        OffsetDateTime from = dateTimeParam(params, "from");
        OffsetDateTime to = dateTimeParam(params, "to");
        if (from != null && to != null && from.isAfter(to)) {
            throw validation("from", "Нижняя граница периода не должна быть позже верхней");
        }
        RegistryCriteria criteria = new RegistryCriteria(
                stringParam(params, "query", MAX_QUERY_LENGTH),
                enumParam(params, "exchangeState", ExchangeState.class),
                enumParam(params, "actualOutcome", ActualOutcome.class),
                enumParam(params, "errorClass", ErrorClass.class),
                stringParam(params, "initiator", MAX_INITIATOR_LENGTH),
                from,
                to,
                pageRequest.page(),
                pageRequest.size());
        ListPage<RegistryRow> result = repository.list(
                criteria, pageRequest.sortColumn().column(), pageRequest.sortColumn().nullsLast(),
                pageRequest.ascending());
        List<OperatorTaskListItem> content = result.content().stream().map(this::toListItem).toList();
        return new OperatorTaskPage(pageRequest.page(), pageRequest.size(), result.totalElements(),
                totalPages(result.totalElements(), pageRequest.size()), content);
    }

    /**
     * Техническая карточка задания. Согласованная точка чтения для WP-03-10:
     * ответы retry/manual-close строятся только этим методом.
     */
    public OperatorTaskDetails details(UUID businessTaskId) {
        TaskCardRow row = repository.findTaskCard(businessTaskId)
                .orElseThrow(OperatorTaskNotFoundException::new);
        return toDetails(row);
    }

    /** Журнал операций доставки задания; 404 для неизвестного идентификатора. */
    public DeliveryOperationPage operations(UUID businessTaskId, Map<String, String> params) {
        requireTask(businessTaskId);
        PageRequest pageRequest = parsePageRequest(params, OPERATION_SORT_COLUMNS, "startedAt");
        ListPage<OperationRow> result = repository.operations(
                businessTaskId, pageRequest.sortColumn().column(), pageRequest.ascending(),
                pageRequest.page(), pageRequest.size());
        List<DeliveryOperation> content = result.content().stream().map(this::toOperation).toList();
        return new DeliveryOperationPage(pageRequest.page(), pageRequest.size(), result.totalElements(),
                totalPages(result.totalElements(), pageRequest.size()), content);
    }

    /**
     * Хронология входящих результатов строго в порядке получения
     * (receiveSeq ASC), включая дубли и сообщения с более ранним occurredAt.
     */
    public InboundResultPage results(UUID businessTaskId, Map<String, String> params) {
        requireTask(businessTaskId);
        PageRequest pageRequest = parsePageRequest(params, Map.of(), null);
        ListPage<ResultRow> result = repository.results(businessTaskId, pageRequest.page(), pageRequest.size());
        List<InboundResult> content = result.content().stream().map(this::toInboundResult).toList();
        return new InboundResultPage(pageRequest.page(), pageRequest.size(), result.totalElements(),
                totalPages(result.totalElements(), pageRequest.size()), content);
    }

    private void requireTask(UUID businessTaskId) {
        if (!repository.taskExists(businessTaskId)) {
            throw new OperatorTaskNotFoundException();
        }
    }

    private OperatorTaskListItem toListItem(RegistryRow row) {
        return new OperatorTaskListItem(
                row.businessTaskId(),
                row.title(),
                row.createdAt(),
                row.initiatorLogin(),
                row.exchangeState() == null ? null : ExchangeState.valueOf(row.exchangeState()),
                ActualOutcome.valueOf(row.actualOutcome()),
                row.lastErrorClass() == null ? null : ErrorClass.valueOf(row.lastErrorClass()),
                row.attemptCount(),
                row.nextAttemptAt(),
                row.manuallyClosed());
    }

    private OperatorTaskDetails toDetails(TaskCardRow row) {
        ErrorClass lastErrorClass = row.lastErrorClass() == null ? null : ErrorClass.valueOf(row.lastErrorClass());
        ManualClose manuallyClosed = row.closeReason() == null ? null
                : new ManualClose(row.closeByLogin(), row.closeClosedAt(), row.closeReason());
        return new OperatorTaskDetails(
                row.businessTaskId(),
                row.title(),
                row.description(),
                row.initiatorLogin(),
                row.createdAt(),
                row.originBusinessTaskId(),
                row.exchangeState() == null ? null : ExchangeState.valueOf(row.exchangeState()),
                row.resultOutcome() == null ? ActualOutcome.NOT_CONFIRMED
                        : ActualOutcome.valueOf(row.resultOutcome()),
                lastErrorClass,
                lastErrorClass == null ? null : row.lastErrorMessage(),
                row.attemptCount(),
                row.nextAttemptAt(),
                row.acceptedAt() != null,
                row.acceptedAt(),
                manuallyClosed);
    }

    private DeliveryOperation toOperation(OperationRow row) {
        OffsetDateTime finishedAt = row.durationMs() == null ? null
                : row.sentAt().plus(row.durationMs(), ChronoUnit.MILLIS);
        return new DeliveryOperation(
                row.operationId(),
                row.businessTaskId(),
                row.sentAt(),
                finishedAt,
                row.durationMs(),
                outcomeOf(row.errorClass()),
                parseJson(row.requestJson()),
                parseJson(row.responseJson()),
                row.errorDetail(),
                row.correlationId());
    }

    private OperationOutcome outcomeOf(String errorClass) {
        if (errorClass == null) {
            return OperationOutcome.ACCEPTED;
        }
        return switch (errorClass) {
            case "PERMANENT_CONTENT_REJECT", "UNPARSEABLE_RESPONSE" -> OperationOutcome.PERMANENT_REJECTION;
            default -> OperationOutcome.TEMPORARY_ERROR;
        };
    }

    private InboundResult toInboundResult(ResultRow row) {
        return new InboundResult(
                row.resultId(),
                row.businessTaskId(),
                row.operationId(),
                ResultOutcome.valueOf(row.outcome()),
                parseJson(row.payloadJson()),
                row.occurredAt(),
                row.receivedAt(),
                row.receiveSequence(),
                ResultChannel.valueOf(row.source()));
    }

    private JsonNode parseJson(String jsonText) {
        if (jsonText == null) {
            return null;
        }
        try {
            return json.readTree(jsonText);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private PageRequest parsePageRequest(Map<String, String> params, Map<String, SortColumn> sortColumns,
                                         String defaultSortField) {
        List<FieldError> errors = new ArrayList<>();
        int page = DEFAULT_PAGE;
        int size = DEFAULT_SIZE;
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
        SortColumn sortColumn = defaultSortField == null ? null : sortColumns.get(defaultSortField);
        boolean ascending = false;
        String rawSort = param(params, "sort");
        if (rawSort != null) {
            String[] parts = rawSort.split(",", -1);
            SortColumn requested = sortColumns.get(parts[0]);
            if (sortColumns.isEmpty() || requested == null || parts.length > 2) {
                errors.add(new FieldError("sort", sortColumns.isEmpty()
                        ? "Сортировка этого журнала фиксирована контрактом"
                        : "Допустимые поля сортировки: " + String.join(", ", sortColumns.keySet())));
            } else if (parts.length == 2 && !parts[1].equals("asc") && !parts[1].equals("desc")) {
                errors.add(new FieldError("sort", "Направление сортировки: asc или desc"));
            } else {
                sortColumn = requested;
                ascending = parts.length == 2 && parts[1].equals("asc");
            }
        }
        if (!errors.isEmpty()) {
            throw new OperatorReadException(400, ErrorCode.VALIDATION_ERROR, "Ошибка валидации запроса", errors);
        }
        return new PageRequest(page, size, ascending, sortColumn);
    }

    private String stringParam(Map<String, String> params, String name, int maxLength) {
        String value = param(params, name);
        if (value != null && value.length() > maxLength) {
            throw validation(name, "Длина параметра не должна превышать " + maxLength);
        }
        return value;
    }

    private <E extends Enum<E>> String enumParam(Map<String, String> params, String name, Class<E> type) {
        String value = param(params, name);
        if (value == null) {
            return null;
        }
        try {
            return Enum.valueOf(type, value).name();
        } catch (IllegalArgumentException e) {
            throw validation(name, "Недопустимое значение: " + value);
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
            throw validation(name, "Параметр должен быть временем в формате ISO-8601");
        }
    }

    private OperatorReadException validation(String field, String message) {
        return new OperatorReadException(400, ErrorCode.VALIDATION_ERROR, "Ошибка валидации запроса",
                List.of(new FieldError(field, message)));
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

    private record SortColumn(String column, boolean nullsLast) {
    }

    private record PageRequest(int page, int size, boolean ascending, SortColumn sortColumn) {
    }
}
