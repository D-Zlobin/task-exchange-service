import { screen, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import {
  jsonResponse,
  pageOf,
  renderConsole,
  resultEntry,
  stubFetch,
} from '../console-harness'

/**
 * S06-WP06-05-07. Регресс отображения попыток доставки в журнале результатов
 * (docs/spec/04-emulator-contract.md §«Независимая консоль владельца»:
 * GET /management/api/results возвращает результаты и попытки их доставки;
 * П07.2–П07.3: число попыток растёт при временных ошибках, запись не
 * переводится в окончательную ошибку): ожидающая запись с неудачными попытками
 * показывает их число и время последней попытки без даты доставки; свежая
 * запись без попыток честно показывает нули и прочерки; доставленная запись
 * показывает и попытки, и время доставки.
 */

const RESULT_RETRY = '10000000-0000-4000-8000-0000000000r1'
const RESULT_NEW = '10000000-0000-4000-8000-0000000000n2'
const RESULT_DONE = '10000000-0000-4000-8000-0000000000d3'

function attemptsHandler() {
  return async (url: string): Promise<Response> => {
    if (url === '/management/api/me') {
      return jsonResponse({ login: 'owner' })
    }
    if (url.startsWith('/management/api/results')) {
      return jsonResponse(
        pageOf([
          resultEntry(3, RESULT_RETRY, {
            delivery: {
              status: 'PENDING',
              attempts: 3,
              lastAttemptAt: '2026-12-08T10:18:00Z',
              deliveredAt: null,
            },
          }),
          resultEntry(2, RESULT_NEW, {
            delivery: { status: 'PENDING', attempts: 0, lastAttemptAt: null, deliveredAt: null },
          }),
          resultEntry(1, RESULT_DONE, {
            delivery: {
              status: 'DELIVERED',
              attempts: 2,
              lastAttemptAt: '2026-12-08T10:17:00Z',
              deliveredAt: '2026-12-08T10:17:05Z',
            },
          }),
        ]),
      )
    }
    return new Response(JSON.stringify({ message: 'not found' }), { status: 404 })
  }
}

function rowOf(resultId: string): HTMLElement[] {
  const row = screen.getAllByRole('row').find((item) => item.textContent?.includes(resultId))
  if (!row) throw new Error(`Строка результата ${resultId} не найдена`)
  return Array.from(row.querySelectorAll('td'))
}

// Ячейки строки журнала по колонкам таблицы результатов
const ATTEMPTS_CELL = 8
const LAST_ATTEMPT_CELL = 9
const DELIVERED_CELL = 10

describe('S06-WP06-05-07: попытки доставки в журнале результатов (контракт §консоль владельца, П07.2–П07.3)', () => {
  it('ожидающие и доставленные записи показывают честные счётчики попыток, время последней попытки и доставки', async () => {
    stubFetch(attemptsHandler())
    renderConsole('/results')

    const table = await screen.findByRole('table')
    expect(screen.getByRole('heading', { name: 'Журнал результатов и доставок' })).toBeInTheDocument()
    expect(within(table).getAllByRole('row')).toHaveLength(4) // заголовок + три записи

    // Ожидающая запись после временных сбоев доставки: попытки есть, доставки нет
    const retryRow = rowOf(RESULT_RETRY)
    expect(retryRow[ATTEMPTS_CELL]).toHaveTextContent('3')
    expect(retryRow[LAST_ATTEMPT_CELL]).toHaveTextContent('2026-12-08 10:18:00 UTC')
    expect(retryRow[DELIVERED_CELL].textContent).toBe('—')
    expect(retryRow[7]).toHaveTextContent('Ожидает доставки')

    // Свежая ожидающая запись без попыток: ноль попыток и прочерки вместо выдуманных времен
    const newRow = rowOf(RESULT_NEW)
    expect(newRow[ATTEMPTS_CELL]).toHaveTextContent('0')
    expect(newRow[LAST_ATTEMPT_CELL].textContent).toBe('—')
    expect(newRow[DELIVERED_CELL].textContent).toBe('—')
    expect(newRow[7]).toHaveTextContent('Ожидает доставки')

    // Доставленная запись: число попыток, время последней попытки и время доставки
    const doneRow = rowOf(RESULT_DONE)
    expect(doneRow[ATTEMPTS_CELL]).toHaveTextContent('2')
    expect(doneRow[LAST_ATTEMPT_CELL]).toHaveTextContent('2026-12-08 10:17:00 UTC')
    expect(doneRow[DELIVERED_CELL]).toHaveTextContent('2026-12-08 10:17:05 UTC')
    expect(doneRow[7]).toHaveTextContent('Доставлен')
  })
})
