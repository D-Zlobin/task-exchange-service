/**
 * Ключ идемпотентности ручной доставки результатов. Каждая новая намеренная
 * команда получает новый криптографически случайный ключ (контракт
 * POST /management/api/results/release); повтор той же незавершённой команды
 * использует прежний ключ и не создаёт вторую доставку.
 */
export function createReleaseIdempotencyKey(): string {
  return crypto.randomUUID()
}
