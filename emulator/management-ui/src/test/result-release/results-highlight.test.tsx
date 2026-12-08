import { fireEvent, screen } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import {
  apiErrorResponse,
  currentLocation,
  jsonResponse,
  pageOf,
  renderConsole,
  requestedUrls,
  resultEntry,
  stubFetch,
  TASK_ID_B,
} from '../console-harness'

const RESULT_A = '10000000-0000-4000-8000-00000000000a'
const RESULT_B = '10000000-0000-4000-8000-00000000000b'
const RESULT_X = '10000000-0000-4000-8000-0000000000ff'

/**
 * Журнал с RESULT_X на второй странице: фильтра по resultId в контракте нет,
 * поэтому подсветка ищет запись последовательным чтением страниц.
 */
function pagedResultsHandler() {
  return async (url: string): Promise<Response> => {
    if (url === '/management/api/me') {
      return jsonResponse({ login: 'owner' })
    }
    if (url.startsWith('/management/api/results')) {
      const page = Number(new URL(url, 'http://console.test').searchParams.get('page') ?? '0')
      if (page === 0) {
        return jsonResponse(
          pageOf([resultEntry(12, RESULT_A), resultEntry(11, RESULT_B)], {
            page: 0,
            size: 10,
            totalElements: 12,
            totalPages: 2,
          }),
        )
      }
      return jsonResponse(
        pageOf([resultEntry(1, RESULT_X, { businessTaskId: TASK_ID_B })], {
          page: 1,
          size: 10,
          totalElements: 12,
          totalPages: 2,
        }),
      )
    }
    return apiErrorResponse(404, 'NOT_FOUND', `Неизвестный путь консоли: ${url}`, url)
  }
}

function rowOf(resultId: string): HTMLElement {
  const row = screen.getAllByRole('row').find((item) => item.textContent?.includes(resultId))
  if (!row) throw new Error(`Строка результата ${resultId} не найдена`)
  return row
}

describe('подсветка записи журнала результатов по ссылке из аудита (WP-04-14)', () => {
  it('находит запись на другой странице журнала, переключается на неё и подсвечивает строку', async () => {
    const calls = stubFetch(pagedResultsHandler())
    renderConsole(`/results?highlightResultId=${RESULT_X}`)

    expect(await screen.findByText(/подсвечены в журнале/)).toBeInTheDocument()
    expect(requestedUrls(calls).some((url) => url.includes('page=1'))).toBe(true)
    expect(await screen.findByText(/Страница 2 из 2/)).toBeInTheDocument()
    expect(rowOf(RESULT_X).className).toContain('data-table__row--highlighted')
    // записи других результатов не подсвечиваются
    expect(rowOf(RESULT_X).parentElement?.querySelectorAll('.data-table__row--highlighted')).toHaveLength(1)

    // сопоставление выполняется только чтением: изменяющих запросов нет
    for (const call of calls) {
      expect(call.init?.method ?? 'GET').toBe('GET')
    }
  })

  it('отсутствующий в журнале resultId даёт явное сообщение, а не пустое состояние', async () => {
    stubFetch(pagedResultsHandler())
    renderConsole('/results?highlightResultId=20000000-0000-4000-8000-000000000099')

    expect(await screen.findByText(/в журнале не найден/)).toBeInTheDocument()
    // журнал при этом остаётся видимым и не подменяется пустым состоянием
    expect(await screen.findByText(/Страница 1 из 2/)).toBeInTheDocument()
    expect(rowOf(RESULT_A)).toBeInTheDocument()
    expect(screen.queryByText(/Журнал результатов пуст/)).not.toBeInTheDocument()
  })

  it('сброс подсветки убирает параметр из адреса и снимает выделение', async () => {
    stubFetch(pagedResultsHandler())
    renderConsole(`/results?highlightResultId=${RESULT_X}`)

    expect(await screen.findByText(/подсвечены в журнале/)).toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Сбросить подсветку' }))

    expect(currentLocation()).toBe('/results')
    expect(screen.queryByText(/подсвечены в журнале/)).not.toBeInTheDocument()
    expect(document.querySelector('.data-table__row--highlighted')).toBeNull()
  })

  it('без параметра подсветки журнал работает как прежде и баннер не показывается', async () => {
    stubFetch(pagedResultsHandler())
    renderConsole('/results')

    expect(await screen.findByText(/Страница 1 из 2/)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Сбросить подсветку' })).not.toBeInTheDocument()
    expect(document.querySelector('.data-table__row--highlighted')).toBeNull()
  })
})
