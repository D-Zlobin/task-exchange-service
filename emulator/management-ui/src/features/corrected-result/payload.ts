export type PayloadParse =
  | { ok: true; value: Record<string, unknown> }
  | { ok: false; message: string }

/**
 * Разбор payload успешного исправленного результата: контракт требует
 * JSON-объект (массивы, скаляры и пустое значение отклоняются сервером,
 * поэтому UI проверяет их до отправки и не расходует команду).
 */
export function parsePayloadObject(text: string): PayloadParse {
  const trimmed = text.trim()
  if (trimmed === '') {
    return { ok: false, message: 'payload обязателен для успешного результата' }
  }
  let parsed: unknown
  try {
    parsed = JSON.parse(trimmed)
  } catch {
    return { ok: false, message: 'payload должен быть корректным JSON' }
  }
  if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) {
    return { ok: false, message: 'payload должен быть JSON-объектом' }
  }
  return { ok: true, value: parsed as Record<string, unknown> }
}
