import { fireEvent, screen, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import {
  apiErrorResponse,
  consoleDataHandler,
  jsonResponse,
  OPERATION_ID_1,
  OPERATION_ID_2,
  OPERATION_ID_3,
  pageOf,
  renderConsole,
  requestedUrls,
  stubFetch,
  TASK_ID_A,
  operationEntry,
} from '../console-harness'

const THREE_OPERATIONS_ONE_TASK = pageOf([
  operationEntry(OPERATION_ID_1, TASK_ID_A, { receivedAt: '2026-12-08T10:15:30Z' }),
  operationEntry(OPERATION_ID_2, TASK_ID_A, {
    receivedAt: '2026-12-08T10:16:30Z',
    outcome: 'TEMPORARY_ERROR',
  }),
  operationEntry(OPERATION_ID_3, TASK_ID_A, {
    receivedAt: '2026-12-08T10:17:30Z',
    outcome: 'PERMANENT_REJECTION',
    rejectionReason: 'Поле title обязательно',
  }),
])

describe('журнал входящих операций (WP-02-11)', () => {
  it('явно показывает связь: несколько operationId относятся к одному businessTaskId', async () => {
    renderOperations({ operations: THREE_OPERATIONS_ONE_TASK })

    expect(await screen.findByRole('table')).toBeInTheDocument()
    expect(screen.getByText(OPERATION_ID_1)).toBeInTheDocument()
    expect(screen.getByText(OPERATION_ID_2)).toBeInTheDocument()
    expect(screen.getByText(OPERATION_ID_3)).toBeInTheDocument()
    const rows = document.querySelectorAll('tbody tr')
    expect(rows).toHaveLength(3)
    for (const row of rows) {
      expect(row).toHaveTextContent(TASK_ID_A)
    }
    expect(screen.getByText(/несколько строк журнала с разными operationId ссылаются на один и тот же businessTaskId и одно фактическое исполнение/)).toBeInTheDocument()
  })

  it('показывает исходы операций с понятными подписями и причиной постоянного отказа', async () => {
    renderOperations({ operations: THREE_OPERATIONS_ONE_TASK })

    const table = await screen.findByRole('table')
    const body = within(table)
    expect(body.getByText('Принята')).toBeInTheDocument()
    expect(body.getByText('Временная ошибка 503')).toBeInTheDocument()
    expect(body.getByText('Постоянный отказ 422')).toBeInTheDocument()
    expect(body.getByText('Поле title обязательно')).toBeInTheDocument()
  })

  it('фильтр по businessTaskId отправляется параметром и предустанавливается из URL', async () => {
    const calls = renderOperations({ operations: THREE_OPERATIONS_ONE_TASK }, `/operations?businessTaskId=${TASK_ID_A}`)

    await screen.findByRole('table')
    expect(screen.getByLabelText('Фильтр по businessTaskId')).toHaveValue(TASK_ID_A)
    expect(requestedUrls(calls).some((url) => url.includes(`businessTaskId=${TASK_ID_A}`))).toBe(true)
  })

  it('применение фильтра из формы перечитывает журнал с параметром', async () => {
    const calls = renderOperations({ operations: THREE_OPERATIONS_ONE_TASK })

    await screen.findByRole('table')
    fireEvent.change(screen.getByLabelText('Фильтр по businessTaskId'), { target: { value: TASK_ID_A } })
    fireEvent.click(screen.getByRole('button', { name: 'Применить' }))

    expect(requestedUrls(calls).some((url) => url.includes(`businessTaskId=${TASK_ID_A}`))).toBe(true)
  })

  it('фильтр по исходу отправляется параметром outcome', async () => {
    const calls = renderOperations({ operations: THREE_OPERATIONS_ONE_TASK })

    await screen.findByRole('table')
    fireEvent.change(screen.getByLabelText('Исход операции'), { target: { value: 'TEMPORARY_ERROR' } })

    expect(requestedUrls(calls).some((url) => url.includes('outcome=TEMPORARY_ERROR'))).toBe(true)
  })

  it('сортировка по заголовку столбца переключает направление', async () => {
    const calls = renderOperations({ operations: THREE_OPERATIONS_ONE_TASK })

    await screen.findByRole('table')
    fireEvent.click(screen.getByRole('button', { name: /Получена/ }))
    expect(requestedUrls(calls).some((url) => url.includes('sort=receivedAt%2Casc'))).toBe(true)
  })

  it('пагинация переключает страницы журнала', async () => {
    const items = Array.from({ length: 11 }, (_, index) =>
      operationEntry(`00000000-0000-4000-8000-${String(index).padStart(12, '0')}`, TASK_ID_A),
    )
    const calls = renderOperations({
      operations: pageOf(items, { size: 10, totalElements: 11, totalPages: 2 }),
    })

    await screen.findByRole('table')
    fireEvent.click(screen.getByRole('button', { name: 'Вперёд' }))
    expect(await screen.findByText(/Страница 2 из 2/)).toBeInTheDocument()
    expect(requestedUrls(calls).some((url) => url.includes('page=1'))).toBe(true)
  })

  it('пустой журнал честно сообщает об отсутствии операций', async () => {
    renderOperations({ operations: pageOf([]) })

    expect(await screen.findByText(/Журнал операций пуст/)).toBeInTheDocument()
    expect(screen.queryByRole('table')).not.toBeInTheDocument()
  })

  it('пустая выборка по фильтрам не маскируется общим пустым состоянием', async () => {
    renderOperations({ operations: pageOf([]) }, `/operations?businessTaskId=${TASK_ID_A}`)

    expect(await screen.findByText(/По заданным фильтрам операции не найдены/)).toBeInTheDocument()
  })

  it('ошибка чтения показывает блок с повтором; повтор перечитывает журнал', async () => {
    let attempts = 0
    stubFetch(async (url) => {
      if (url === '/management/api/me') {
        return jsonResponse({ login: 'owner' })
      }
      if (url.startsWith('/management/api/operations')) {
        attempts += 1
        if (attempts === 1) {
          return Promise.reject(new TypeError('fetch failed'))
        }
        return jsonResponse(THREE_OPERATIONS_ONE_TASK)
      }
      return apiErrorResponse(404, 'NOT_FOUND', url, url)
    })
    renderConsole('/operations')

    expect(await screen.findByRole('alert')).toHaveTextContent('Сетевой сбой')
    fireEvent.click(screen.getByRole('button', { name: 'Повторить' }))

    expect(await screen.findByRole('table')).toBeInTheDocument()
    expect(attempts).toBe(2)
  })

  it('в журнале нет редактирующих элементов: только фильтры, сортировка и пагинация', async () => {
    renderOperations({ operations: THREE_OPERATIONS_ONE_TASK })

    await screen.findByRole('table')
    for (const button of screen.getAllByRole('button')) {
      expect(button.textContent).not.toMatch(/редакт|удалить|создать|изменить|повторить операци|достав/i)
    }
    expect(screen.queryByRole('checkbox')).not.toBeInTheDocument()
  })

  it('все запросы журнала идут под /management/api/', async () => {
    const calls = renderOperations({ operations: THREE_OPERATIONS_ONE_TASK })

    await screen.findByRole('table')
    expect(requestedUrls(calls).every((url) => url.startsWith('/management/api/'))).toBe(true)
  })
})

function renderOperations(
  data: Parameters<typeof consoleDataHandler>[0],
  path = '/operations',
) {
  const calls = stubFetch(consoleDataHandler(data))
  renderConsole(path)
  return calls
}
