package com.secreate.backend.task.command.api;

/**
 * Результат обработки POST /api/tasks: создано новое задание (201)
 * или возвращён результат прежнего запроса (200).
 */
public record TaskCommandResult(boolean created, TaskDetails details) {
}
