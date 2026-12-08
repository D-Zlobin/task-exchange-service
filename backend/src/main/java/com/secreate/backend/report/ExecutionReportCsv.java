package com.secreate.backend.report;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.StringJoiner;

/**
 * Рендер CSV-выгрузки отчёта фактического успеха: заголовок и строки из того
 * же dataset, что и JSON-отчёт, в том же порядке. Экранирование по RFC 4180
 * (поле с запятой, кавычкой, CR или LF заключается в двойные кавычки,
 * внутренние кавычки удваиваются), разделитель строк CRLF, кодировка UTF-8
 * задаётся на HTTP-уровне. Времена — ISO-8601 в UTC, отсутствующие значения —
 * пустые поля.
 */
final class ExecutionReportCsv {

    static final String HEADER = "businessTaskId,title,initiatorLogin,occurredAt,succeededAt,"
            + "manualClosePreceded,manualClosedAt,manualCloseReason";

    private ExecutionReportCsv() {
    }

    static String render(List<ExecutionReportItem> items) {
        StringBuilder csv = new StringBuilder(HEADER).append("\r\n");
        for (ExecutionReportItem item : items) {
            StringJoiner row = new StringJoiner(",", "", "\r\n");
            row.add(escape(item.businessTaskId().toString()));
            row.add(escape(item.title()));
            row.add(escape(item.initiatorLogin()));
            row.add(escape(format(item.occurredAt())));
            row.add(escape(format(item.succeededAt())));
            row.add(Boolean.toString(item.manualClosePreceded()));
            row.add(escape(format(item.manualClosedAt())));
            row.add(escape(item.manualCloseReason()));
            csv.append(row);
        }
        return csv.toString();
    }

    private static String format(OffsetDateTime value) {
        if (value == null) {
            return "";
        }
        return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(value.withOffsetSameInstant(ZoneOffset.UTC));
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        if (value.indexOf(',') < 0 && value.indexOf('"') < 0
                && value.indexOf('\r') < 0 && value.indexOf('\n') < 0) {
            return value;
        }
        return '"' + value.replace("\"", "\"\"") + '"';
    }
}
