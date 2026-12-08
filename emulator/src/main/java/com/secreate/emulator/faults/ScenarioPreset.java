package com.secreate.emulator.faults;

import java.util.Arrays;

/**
 * Фиксированные пресеты поведения эмулятора (docs/spec/04-emulator-contract.md
 * §«Фиксированные пресеты»). Одновременно активен ровно один пресет; он глобален
 * для новых входящих операций и сохраняется в singleton-строке scenario_state.
 * Значения совпадают с CHECK-ограничениями БД и enum ScenarioPreset OpenAPI.
 */
public enum ScenarioPreset {

    NORMAL,
    UNAVAILABLE,
    THREE_TEMPORARY_FAILURES,
    LOST_RESPONSE_AFTER_EXECUTION,
    PERMANENT_CONTENT_REJECTION,
    EXECUTION_FAILURE,
    DELAYED_RESULT_10S,
    MANUAL_RESULT_DELIVERY;

    public static ScenarioPreset fromCode(String code) {
        return Arrays.stream(values())
                .filter(preset -> preset.name().equals(code))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Неизвестный пресет в scenario_state: " + code));
    }
}
