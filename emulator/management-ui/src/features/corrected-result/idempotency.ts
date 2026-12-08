/**
 * Ключ идемпотентности создания исправленного результата. Каждая новая
 * намеренная команда получает новый криптографически случайный ключ (контракт
 * POST /management/api/tasks/{businessTaskId}/results); повтор той же
 * незавершённой команды использует прежний ключ и не создаёт второй результат.
 */
export function createCorrectedResultIdempotencyKey(): string {
  return crypto.randomUUID()
}
