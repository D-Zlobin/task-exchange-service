package com.secreate.emulator.management.correctedresult;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Создание исправленного результата владельцем:
 * POST /management/api/tasks/{businessTaskId}/results. Доступ — только с
 * серверной сессией владельца (ROLE_OWNER), см. OwnerSecurityConfig. Каждая
 * команда защищена Idempotency-Key: двойной клик с тем же ключом возвращает
 * ранее созданный результат без второй записи, повторного бизнес-исполнения и
 * ложного аудита. Ответ — 201 и для создания, и для идемпотентного повтора
 * (контракт операции не предусматривает другого успешного статуса).
 */
@RestController
@RequestMapping("/management/api")
@Validated
public class CorrectedResultController {

    private final CorrectedResultService correctedResultService;

    public CorrectedResultController(CorrectedResultService correctedResultService) {
        this.correctedResultService = correctedResultService;
    }

    @PostMapping("/tasks/{businessTaskId}/results")
    public ResponseEntity<CreatedResultView> create(
            @PathVariable String businessTaskId,
            @RequestHeader("Idempotency-Key")
            @NotBlank(message = "Idempotency-Key обязателен")
            @Size(max = 255, message = "Idempotency-Key не длиннее 255 символов") String idempotencyKey,
            @RequestBody(required = false) JsonNode body,
            Authentication authentication) {
        CreatedResultView view = correctedResultService.create(
                idempotencyKey, businessTaskId, body, authentication.getName());
        return ResponseEntity.status(HttpStatus.CREATED).body(view);
    }
}