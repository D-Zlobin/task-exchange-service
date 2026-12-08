package com.secreate.backend.integration.results;

import com.secreate.backend.security.api.ErrorResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;

/**
 * Callback эмулятора POST /api/integration/results (контракт
 * receiveIntegrationResult основного OpenAPI): техническая аутентификация
 * X-Service-Token фильтром безопасности, каждое корректное сообщение
 * сохраняется отдельной записью и обновляет актуальное фактическое состояние;
 * повреждённые и неизвестные сообщения отклоняются без незаметного изменения
 * состояния и фиксируются в реестре входящих ошибок. Схема IntegrationResultAccepted.
 */
@RestController
@RequestMapping("/api/integration")
public class IntegrationResultController {

    static final String RESULTS_PATH = "/api/integration/results";

    private final ResultProcessingService processingService;

    public IntegrationResultController(ResultProcessingService processingService) {
        this.processingService = processingService;
    }

    @PostMapping("/results")
    public ResponseEntity<?> receive(@RequestBody(required = false) String rawBody) {
        ResultProcessingService.Acceptance outcome = processingService.receive(
                rawBody == null ? "" : rawBody);
        if (outcome.accepted()) {
            return ResponseEntity.accepted().body(new IntegrationResultAccepted(outcome.receivedAt()));
        }
        return ResponseEntity.status(outcome.errorStatus()).body(ErrorResponse.of(
                outcome.errorStatus(), outcome.errorCode(), outcome.errorMessage(), RESULTS_PATH));
    }

    /** Ответ 202 по схеме IntegrationResultAccepted основного OpenAPI. */
    public record IntegrationResultAccepted(OffsetDateTime receivedAt) {
    }
}
