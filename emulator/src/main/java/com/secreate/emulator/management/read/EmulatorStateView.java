package com.secreate.emulator.management.read;

/**
 * Сводная панель эмулятора (контракт EmulatorStateView): активный фиксированный
 * пресет и независимые счётчики журналов эмулятора. Счётчики вычисляются
 * фактическими COUNT по собственным таблицам и не зависят от основной БД.
 */
public record EmulatorStateView(
        String activeScenario,
        long tasksReceived,
        long operationsReceived,
        long executionsCompleted,
        long resultsPendingDelivery) {
}
