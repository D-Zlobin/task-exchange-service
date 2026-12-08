package com.secreate.emulator.management.scenario;

import com.fasterxml.jackson.databind.JsonNode;
import com.secreate.emulator.faults.ScenarioPreset;

import java.util.Set;

/**
 * Явный разбор и валидация SetScenarioRequest. Как и во внешнем контуре,
 * схема проверяется вручную: ровно одно поле scenario со строковым значением
 * из фиксированного набора восьми пресетов; любое отклонение — 400.
 */
final class SetScenarioRequestParser {

    private static final String FIELD = "scenario";

    private SetScenarioRequestParser() {
    }

    static ScenarioPreset parse(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new InvalidScenarioRequestException("Тело запроса должно быть JSON-объектом");
        }
        Set<String> fields = iterableToSet(body.fieldNames());
        if (!fields.equals(Set.of(FIELD))) {
            throw new InvalidScenarioRequestException("Запрос должен содержать ровно одно поле: " + FIELD);
        }
        JsonNode value = body.get(FIELD);
        if (value == null || !value.isTextual()) {
            throw new InvalidScenarioRequestException("Поле " + FIELD + " должно быть строкой");
        }
        String code = value.asText();
        try {
            return ScenarioPreset.valueOf(code);
        } catch (IllegalArgumentException exception) {
            throw new InvalidScenarioRequestException("Недопустимый пресет поведения: " + code);
        }
    }

    private static Set<String> iterableToSet(java.util.Iterator<String> iterator) {
        Set<String> fields = new java.util.HashSet<>();
        iterator.forEachRemaining(fields::add);
        return fields;
    }
}
