package com.secreate.emulator.faults;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Удержание синхронного ответа пресета LOST_RESPONSE_AFTER_EXECUTION: исполнение
 * и результат уже сохранены, а ответ задерживается дольше таймаута клиента, так
 * что основной backend получает таймаут (потерянный ответ). Длительность
 * настраивается (emulator.faults.lost-response-block-ms) и в профильных тестах
 * сокращается; значение по умолчанию заведомо превышает клиентские таймауты
 * доставки. Удержание не отменяет сохранённое исполнение и не влияет на
 * доступность результата сверке.
 */
@Component
public class LostResponseDelayer {

    private final long blockMs;

    public LostResponseDelayer(@Value("${emulator.faults.lost-response-block-ms:30000}") long blockMs) {
        this.blockMs = blockMs;
    }

    public void block() {
        if (blockMs <= 0) {
            return;
        }
        try {
            Thread.sleep(blockMs);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }
}
