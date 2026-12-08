package com.secreate.emulator.execution;

/**
 * Устаревший маркер неподдержанного пресета этапа WP-02-04: на текущем шаге
 * все восемь пресетов реализованы в {@link TaskSubmissionProcessor} и тип
 * больше не выбрасывается. Класс сохранён, поскольку общий обработчик ошибок
 * внешнего контура (api/) ссылается на этот тип; обращаться к нему как к
 * актуальной ошибке приёма не следует.
 */
public class UnsupportedScenarioException extends RuntimeException {

    public UnsupportedScenarioException(String activePreset) {
        super("Активный пресет не поддержан на текущем шаге: " + activePreset);
    }
}
