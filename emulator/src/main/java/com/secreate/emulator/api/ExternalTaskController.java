package com.secreate.emulator.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.secreate.emulator.execution.SubmissionReceipt;
import com.secreate.emulator.execution.TaskSubmissionService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Приём внешних заданий. Каждый запрос с новым operationId записывается как
 * отдельная операция; ответ 202 — подтверждение приёма, а не запись о
 * фактическом исполнении.
 */
@RestController
@RequestMapping("/external-api")
public class ExternalTaskController {

    private final TaskSubmissionService submissionService;

    public ExternalTaskController(TaskSubmissionService submissionService) {
        this.submissionService = submissionService;
    }

    @PostMapping("/tasks")
    public ResponseEntity<SubmitExternalTaskResponse> submitTask(@RequestBody(required = false) JsonNode body) {
        SubmitExternalTaskRequest request = SubmitExternalTaskRequestParser.parse(body);
        SubmissionReceipt receipt = submissionService.submit(request);
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(new SubmitExternalTaskResponse(
                        receipt.businessTaskId(), receipt.operationId(), SubmissionReceipt.STATUS_ACCEPTED));
    }
}
