import { describe, expect, it } from 'vitest'
import { correctedDeliveryNote } from '../../features/corrected-result/delivery-note'
import { normalizeOccurredAtUtc } from '../../features/corrected-result/occurred-at'
import { parsePayloadObject } from '../../features/corrected-result/payload'

describe('нормализация occurredAt в UTC date-time (WP-04-13)', () => {
  it('пустое значение отклоняется: occurredAt обязателен', () => {
    expect(normalizeOccurredAtUtc('')).toEqual({
      ok: false,
      message: 'Укажите явное время наступления исхода occurredAt',
    })
    expect(normalizeOccurredAtUtc('   ').ok).toBe(false)
  })

  it('значение datetime-local без секунд дополняется секундами и суффиксом Z (UTC)', () => {
    expect(normalizeOccurredAtUtc('2026-12-08T09:00')).toEqual({
      ok: true,
      value: '2026-12-08T09:00:00Z',
    })
  })

  it('значение datetime-local с секундами передаётся как UTC date-time с суффиксом Z', () => {
    expect(normalizeOccurredAtUtc('2026-12-08T09:00:45')).toEqual({
      ok: true,
      value: '2026-12-08T09:00:45Z',
    })
  })

  it('более ранний момент времени принимается без ограничений', () => {
    const parsed = normalizeOccurredAtUtc('2020-01-01T00:00')
    expect(parsed).toEqual({ ok: true, value: '2020-01-01T00:00:00Z' })
  })

  it('некорректная дата-время отклоняется с понятным сообщением', () => {
    expect(normalizeOccurredAtUtc('не-дата').ok).toBe(false)
    expect(normalizeOccurredAtUtc('2026-13-40T99:99')).toEqual({
      ok: false,
      message: 'Время наступления исхода occurredAt должно быть корректной датой-временем',
    })
  })
})

describe('разбор payload успешного исправленного результата (WP-04-13)', () => {
  it('пустой payload отклоняется: он обязателен для SUCCESS', () => {
    expect(parsePayloadObject('')).toEqual({
      ok: false,
      message: 'payload обязателен для успешного результата',
    })
    expect(parsePayloadObject('  ').ok).toBe(false)
  })

  it('JSON-объект принимается и разбирается', () => {
    expect(parsePayloadObject('{"status":"ok","attempt":2}')).toEqual({
      ok: true,
      value: { status: 'ok', attempt: 2 },
    })
    expect(parsePayloadObject('{}')).toEqual({ ok: true, value: {} })
  })

  it('некорректный JSON отклоняется', () => {
    expect(parsePayloadObject('{не json')).toEqual({
      ok: false,
      message: 'payload должен быть корректным JSON',
    })
  })

  it('массив, скаляр и null отклоняются: контракт требует JSON-объект', () => {
    expect(parsePayloadObject('[1,2]')).toEqual({
      ok: false,
      message: 'payload должен быть JSON-объектом',
    })
    expect(parsePayloadObject('42').ok).toBe(false)
    expect(parsePayloadObject('"строка"').ok).toBe(false)
    expect(parsePayloadObject('null').ok).toBe(false)
  })
})

describe('ожидание доставки исправленного результата по пресету (WP-04-13)', () => {
  it('MANUAL_RESULT_DELIVERY явно сообщает об ожидании ручного release без автоматического callback', () => {
    const note = correctedDeliveryNote('MANUAL_RESULT_DELIVERY')
    expect(note).toContain('MANUAL_RESULT_DELIVERY')
    expect(note).toContain('автоматический callback не отправляется')
    expect(note).toContain('PENDING')
    expect(note).toContain('release')
  })

  it('LOST_RESPONSE_AFTER_EXECUTION сообщает об удержании callback до NORMAL', () => {
    const note = correctedDeliveryNote('LOST_RESPONSE_AFTER_EXECUTION')
    expect(note).toContain('HELD')
    expect(note).toContain('NORMAL')
  })

  it('DELAYED_RESULT_10S сообщает об отложенной автодоставке', () => {
    expect(correctedDeliveryNote('DELAYED_RESULT_10S')).toContain('10 секунд')
  })

  it('обычные пресеты описывают их обычное правило автоматической доставки', () => {
    for (const preset of ['NORMAL', 'UNAVAILABLE', 'EXECUTION_FAILURE'] as const) {
      const note = correctedDeliveryNote(preset)
      expect(note).toContain(preset)
      expect(note).toContain('автоматическая доставка')
      expect(note).not.toContain('автоматический callback не отправляется')
    }
  })

  it('без прочитанного пресета текст не обещает автоматическую доставку', () => {
    const note = correctedDeliveryNote(null)
    expect(note).toContain('активным пресетом')
    expect(note).not.toContain('автоматическая доставка ближайшим циклом')
  })
})
