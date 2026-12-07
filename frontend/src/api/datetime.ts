export interface FormatUtcOptions {
  /** Часовой пояс показа; по умолчанию — локальный пояс пользователя. */
  timeZone?: string
  locale?: string
}

const DEFAULT_LOCALE = 'ru-RU'
const EMPTY_VALUE = '—'

/** Парсит время в формате date-time контракта (UTC, RFC 3339); null, если не распознано. */
export function parseUtcDateTime(value: string): Date | null {
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? null : date
}

export function localTimeZone(): string {
  return Intl.DateTimeFormat().resolvedOptions().timeZone
}

/**
 * Показывает UTC-время из контракта в локальном часовом поясе пользователя.
 * Пустое значение показывается как «—»; нераспознанное возвращается как есть,
 * чтобы данные не подменялись и не терялись.
 */
export function formatUtcAsLocal(value: string | null | undefined, options?: FormatUtcOptions): string {
  if (value === null || value === undefined || value === '') {
    return EMPTY_VALUE
  }
  const date = parseUtcDateTime(value)
  if (!date) {
    return value
  }
  return new Intl.DateTimeFormat(options?.locale ?? DEFAULT_LOCALE, {
    dateStyle: 'medium',
    timeStyle: 'medium',
    hour12: false,
    ...(options?.timeZone ? { timeZone: options.timeZone } : {}),
  }).format(date)
}
