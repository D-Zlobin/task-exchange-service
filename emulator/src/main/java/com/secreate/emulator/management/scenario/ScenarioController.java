package com.secreate.emulator.management.scenario;

import com.fasterxml.jackson.databind.JsonNode;
import com.secreate.emulator.faults.ScenarioPreset;
import com.secreate.emulator.management.read.EmulatorStateView;
import com.secreate.emulator.management.read.ManagementReadService;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Выбор глобального пресета поведения эмулятора (контракт
 * PUT /management/api/scenario, operationId managementSetScenario). Доступ —
 * только с серверной сессией владельца (ROLE_OWNER), см. OwnerSecurityConfig.
 * Успешная смена сохраняется, авторствуется текущим владельцем и пишет
 * SCENARIO_CHANGED во внешний аудит; ответ 200 возвращает новое состояние
 * эмулятора той же схемы, что и GET /management/api/state.
 */
@RestController
@RequestMapping("/management/api")
public class ScenarioController {

    private final ScenarioChangeService scenarioChangeService;
    private final ManagementReadService readService;

    public ScenarioController(ScenarioChangeService scenarioChangeService, ManagementReadService readService) {
        this.scenarioChangeService = scenarioChangeService;
        this.readService = readService;
    }

    @PutMapping(value = "/scenario", consumes = MediaType.APPLICATION_JSON_VALUE)
    public EmulatorStateView setScenario(@RequestBody(required = false) JsonNode body,
                                         Authentication authentication) {
        ScenarioPreset preset = SetScenarioRequestParser.parse(body);
        scenarioChangeService.change(preset, authentication.getName());
        return readService.state();
    }
}
