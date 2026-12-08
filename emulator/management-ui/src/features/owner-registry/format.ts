/**
 * Детерминированное отображение момента времени UTC из контракта (ISO 8601)
 * в формате `YYYY-MM-DD HH:mm:ss UTC` — без зависимости от локали и часового
 * пояса окружения, чтобы журналы читались одинаково в консоли и тестах.
 */
export function formatUtcDateTime(value: string): string {
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) {
    return value
  }
  const iso = date.toISOString()
  return `${iso.slice(0, 10)} ${iso.slice(11, 19)} UTC`
}
