package com.secreate.emulator.api.reconciliation;

import com.fasterxml.jackson.databind.JsonNode;
import com.secreate.emulator.callback.CallbackDeliveryExecutor;
import com.secreate.emulator.callback.PendingDeliveryResult;
import com.secreate.emulator.callback.ResultMessageFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Курсорная выборка результатов для периодической сверки основного backend.
 * Только SELECT: журналы, состояния доставки и счётчики эмулятора не
 * изменяются. Выбираются результаты со sequence &gt; after в порядке возрастания
 * sequence независимо от delivery_mode/delivery_status — удержанные, отложенные,
 * ожидающие ручной доставки и уже доставленные результаты доступны сверке.
 * Запрос читает limit + 1 строк, чтобы вычислить hasMore без второго запроса;
 * элементы строятся тем же {@link ResultMessageFactory}, что и callback, —
 * сверка и callback несут одинаковую семантику результата.
 */
@Service
public class ReconciliationResultsService {

    private final JdbcTemplate jdbcTemplate;
    private final ResultMessageFactory resultMessageFactory;

    public ReconciliationResultsService(JdbcTemplate jdbcTemplate, ResultMessageFactory resultMessageFactory) {
        this.jdbcTemplate = jdbcTemplate;
        this.resultMessageFactory = resultMessageFactory;
    }

    @Transactional(readOnly = true)
    public ReconciliationResultsResponse resultsAfter(long after, int limit) {
        List<PendingDeliveryResult> fetched = jdbcTemplate.query(
                CallbackDeliveryExecutor.DELIVERY_SELECT + " WHERE r.seq > ? ORDER BY r.seq ASC LIMIT ?",
                CallbackDeliveryExecutor.DELIVERY_ROW_MAPPER, after, limit + 1);
        boolean hasMore = fetched.size() > limit;
        List<PendingDeliveryResult> page = hasMore ? fetched.subList(0, limit) : fetched;
        List<JsonNode> items = page.stream().map(resultMessageFactory::create).toList();
        long nextCursor = page.isEmpty() ? after : page.get(page.size() - 1).seq();
        return new ReconciliationResultsResponse(items, nextCursor, hasMore);
    }
}
