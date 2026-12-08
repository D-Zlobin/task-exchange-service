import { describe, expect, it } from 'vitest'
import {
  appendResultId,
  countOccurrences,
  moveOrderEntry,
  removeOrderEntry,
  removeResultId,
  RESULT_SORT_FIELDS,
  sameOrder,
} from '../../features/result-release/release-order'

const A = 'result-a'
const B = 'result-b'
const C = 'result-c'

describe('очередь ручной доставки результатов (WP-03-08)', () => {
  it('добавляет resultId в конец очереди, включая намеренный повтор для демонстрации дубля', () => {
    expect(appendResultId([], B)).toEqual([B])
    expect(appendResultId([B], A)).toEqual([B, A])
    expect(appendResultId([B, A], B)).toEqual([B, A, B])
  })

  it('снятие отметки убирает все вхождения ID из очереди', () => {
    expect(removeResultId([B, A, B], B)).toEqual([A])
    expect(removeResultId([A], C)).toEqual([A])
  })

  it('перемещение вверх/вниз меняет только соседние позиции и уважает границы', () => {
    expect(moveOrderEntry([A, B, C], 2, -1)).toEqual([A, C, B])
    expect(moveOrderEntry([A, C, B], 0, 1)).toEqual([C, A, B])
    expect(moveOrderEntry([A, B], 0, -1)).toEqual([A, B])
    expect(moveOrderEntry([A, B], 1, 1)).toEqual([A, B])
  })

  it('removeOrderEntry убирает один элемент по позиции, оставляя повторы', () => {
    expect(removeOrderEntry([B, A, B], 1)).toEqual([B, B])
    expect(removeOrderEntry([B, A, B], 2)).toEqual([B, A])
  })

  it('sameOrder различает состав и порядок; countOccurrences считает дубли', () => {
    expect(sameOrder([B, A], [B, A])).toBe(true)
    expect(sameOrder([B, A], [A, B])).toBe(false)
    expect(sameOrder([B], [B, B])).toBe(false)
    expect(countOccurrences([B, A, B], B)).toBe(2)
    expect(countOccurrences([B, A, B], A)).toBe(1)
    expect(countOccurrences([B, A, B], C)).toBe(0)
  })

  it('доступные поля сортировки журнала результатов соответствуют контракту', () => {
    expect(RESULT_SORT_FIELDS).toEqual(['sequence', 'occurredAt', 'resultId'])
  })
})
