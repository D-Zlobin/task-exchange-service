package com.secreate.emulator.management.release;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Ручная доставка результатов владельцем: POST /management/api/results/release.
 * Доступ — только с серверной сессией владельца (ROLE_OWNER), см.
 * OwnerSecurityConfig. Каждая команда защищена Idempotency-Key и исполняется
 * строго в указанном порядке, включая намеренные дубли resultId.
 */
@RestController
@RequestMapping("/management/api")
@Validated
public class ReleaseResultsController {

    private final ReleaseResultsService releaseService;

    public ReleaseResultsController(ReleaseResultsService releaseService) {
        this.releaseService = releaseService;
    }

    @PostMapping("/results/release")
    public ReleaseResultsResponse release(
            @RequestHeader("Idempotency-Key")
            @NotBlank(message = "Idempotency-Key обязателен")
            @Size(max = 255, message = "Idempotency-Key не длиннее 255 символов") String idempotencyKey,
            @Valid @RequestBody ReleaseResultsRequest request,
            Authentication authentication) {
        return releaseService.release(idempotencyKey, request, authentication.getName());
    }
}
