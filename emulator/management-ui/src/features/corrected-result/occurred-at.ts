export type OccurredAtParse =
  | { ok: true; value: string }
  | { ok: false; message: string }

/**
 * Перевод значения поля datetime-local в явный UTC date-time контракта
 * CreateCorrectedResultRequest.occurredAt: введённое время трактуется как UTC
 * и передаётся с суффиксом Z (секунды дополняются, если поле их не вернуло).
 * Значение может быть любым корректным моментом, включая более ранний, чем
 * предыдущее сообщение, — так воспроизводится задержанный результат.
 */
export function normalizeOccurredAtUtc(value: string): OccurredAtParse {
  const trimmed = value.trim()
  if (trimmed === '') {
    return { ok: false, message: 'Укажите явное время наступления исхода occurredAt' }
  }
  const withSeconds = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/.test(trimmed) ? `${trimmed}:00` : trimmed
  const iso = `${withSeconds}Z`
  if (Number.isNaN(new Date(iso).getTime())) {
    return { ok: false, message: 'Время наступления исхода occurredAt должно быть корректной датой-временем' }
  }
  return { ok: true, value: iso }
}
