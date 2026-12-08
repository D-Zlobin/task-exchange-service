package com.secreate.emulator.management.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.secreate.emulator.management.auth.ErrorResponse;

import java.io.IOException;
import java.io.StringWriter;

/**
 * Сериализация ErrorResponse для servlet-обработчиков безопасности.
 */
final class ManagementErrorJson {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ManagementErrorJson() {
    }

    static String write(ErrorResponse body) throws IOException {
        StringWriter writer = new StringWriter();
        MAPPER.writeValue(writer, body);
        return writer.toString();
    }
}
