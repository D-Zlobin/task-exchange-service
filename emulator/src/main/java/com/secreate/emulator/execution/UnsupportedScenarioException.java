package com.secreate.emulator.execution;

/**
 * Активный пресет поведения не реализован на текущем шаге (поддержан только
 * NORMAL); выбирается отдельным управляющим API консоли владельца.
 */
public class UnsupportedScenarioException extends RuntimeException {

    public UnsupportedScenarioException(String activePreset) {
        super("Активный пресет не поддержан на текущем шаге: " + activePreset);
    }
}
