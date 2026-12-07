import { describe, expect, it } from 'vitest'
import { formatUtcAsLocal, localTimeZone, parseUtcDateTime } from '../api/datetime'

describe('UTC→local helpers', () => {
  it('показывает одно и то же UTC-время в разных часовых поясах', () => {
    expect(formatUtcAsLocal('2026-12-07T12:00:00Z', { timeZone: 'UTC' })).toBe('7 дек. 2026 г., 12:00:00')
    expect(formatUtcAsLocal('2026-12-07T12:00:00Z', { timeZone: 'Europe/Moscow' })).toBe('7 дек. 2026 г., 15:00:00')
  })

  it('по умолчанию использует локальный часовой пояс пользователя', () => {
    const instant = '2026-12-07T12:00:00Z'
    const expected = new Intl.DateTimeFormat('ru-RU', {
      dateStyle: 'medium',
      timeStyle: 'medium',
      hour12: false,
      timeZone: localTimeZone(),
    }).format(new Date(instant))

    expect(formatUtcAsLocal(instant)).toBe(expected)
  })

  it('пустое и нераспознанное значение не подменяются', () => {
    expect(formatUtcAsLocal(null)).toBe('—')
    expect(formatUtcAsLocal('')).toBe('—')
    expect(formatUtcAsLocal('not-a-date')).toBe('not-a-date')
  })

  it('parseUtcDateTime парсит время контракта и отклоняет мусор', () => {
    expect(parseUtcDateTime('2026-12-07T10:00:00Z')?.toISOString()).toBe('2026-12-07T10:00:00.000Z')
    expect(parseUtcDateTime('bad')).toBeNull()
  })
})
