import { fireEvent, screen, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import {
  apiErrorResponse,
  consoleDataHandler,
  executionEntry,
  jsonResponse,
  pageOf,
  renderConsole,
  requestedUrls,
  stubFetch,
  TASK_ID_A,
  TASK_ID_B,
} from '../console-harness'

const TWO_EXECUTIONS = pageOf([
  executionEntry(1, TASK_ID_A, { outcome: 'SUCCESS', occurredAt: '2026-12-08T10:16:00Z' }),
  executionEntry(2, TASK_ID_B, { outcome: 'FAILURE', occurredAt: '2026-12-08T11:00:00Z' }),
])

function renderExecutions(
  data: Parameters<typeof consoleDataHandler>[0],
  path = '/executions',
) {
  const calls = stubFetch(consoleDataHandler(data))
  renderConsole(path)
  return calls
}

describe('журнал бизнес-исполнений (WP-02-11)', () => {
  it('показывает одну запись исполнения на businessTaskId с фактическим исходом', async () => {
    renderExecutions({ executions: TWO_EXECUTIONS })

    const table = await screen.findByRole('table')
    const body = within(table)
    expect(body.getByText('#1')).toBeInTheDocument()
    expect(body.getByText('#2')).toBeInTheDocument()
    expect(body.getByText('Успешное исполнение')).toBeInTheDocument()
    expect(body.getByText('Ошибка исполнения')).toBeInTheDocument()
    expect(body.getByText(TASK_ID_A)).toBeInTheDocument()
    expect(body.getByText(TASK_ID_B)).toBeInTheDocument()
    expect(screen.getByText(/на один businessTaskId приходится не более одной записи/)).toBeInTheDocument()
  })

  it('фильтр по businessTaskId предустанавливается из URL и отправляется параметром', async () => {
    const calls = renderExecutions({ executions: TWO_EXECUTIONS }, `/executions?businessTaskId=${TASK_ID_A}`)

    await screen.findByRole('table')
    expect(screen.getByLabelText('Фильтр по businessTaskId')).toHaveValue(TASK_ID_A)
    expect(requestedUrls(calls).some((url) => url.includes(`businessTaskId=${TASK_ID_A}`))).toBe(true)
  })

  it('фильтр по исходу исполнения отправляется параметром outcome', async () => {
    const calls = renderExecutions({ executions: TWO_EXECUTIONS })

    await screen.findByRole('table')
    fireEvent.change(screen.getByLabelText('Исход исполнения'), { target: { value: 'FAILURE' } })

    expect(requestedUrls(calls).some((url) => url.includes('outcome=FAILURE'))).toBe(true)
  })

  it('сортировка по времени и пагинация работают', async () => {
    const items = Array.from({ length: 11 }, (_, index) => executionEntry(index + 1, TASK_ID_A))
    const calls = renderExecutions({
      executions: pageOf(items, { size: 10, totalElements: 11, totalPages: 2 }),
    })

    await screen.findByRole('table')
    fireEvent.click(screen.getByRole('button', { name: /Наступил/ }))
    expect(requestedUrls(calls).some((url) => url.includes('sort=occurredAt%2Casc'))).toBe(true)

    await screen.findByRole('table')
    fireEvent.click(screen.getByRole('button', { name: 'Вперёд' }))
    expect(await screen.findByText(/Страница 2 из 2/)).toBeInTheDocument()
    expect(requestedUrls(calls).some((url) => url.includes('page=1'))).toBe(true)
  })

  it('пустой журнал честно сообщает, что исполнений ещё не было', async () => {
    renderExecutions({ executions: pageOf([]) })

    expect(await screen.findByText(/ни одно бизнес-задание ещё не исполнялось/)).toBeInTheDocument()
    expect(screen.queryByRole('table')).not.toBeInTheDocument()
  })

  it('пустая выборка по фильтрам не маскируется общим пустым состоянием', async () => {
    renderExecutions({ executions: pageOf([]) }, `/executions?outcome=FAILURE`)

    expect(await screen.findByText(/По заданным фильтрам исполнения не найдены/)).toBeInTheDocument()
  })

  it('ошибка чтения показывает блок с повтором; повтор перечитывает журнал', async () => {
    let attempts = 0
    stubFetch(async (url) => {
      if (url === '/management/api/me') {
        return jsonResponse({ login: 'owner' })
      }
      if (url.startsWith('/management/api/executions')) {
        attempts += 1
        if (attempts === 1) {
          return Promise.reject(new TypeError('fetch failed'))
        }
        return jsonResponse(TWO_EXECUTIONS)
      }
      return apiErrorResponse(404, 'NOT_FOUND', url, url)
    })
    renderConsole('/executions')

    expect(await screen.findByRole('alert')).toHaveTextContent('Сетевой сбой')
    fireEvent.click(screen.getByRole('button', { name: 'Повторить' }))

    expect(await screen.findByRole('table')).toBeInTheDocument()
    expect(attempts).toBe(2)
  })

  it('журнал исполнений нельзя редактировать: изменяющих элементов нет', async () => {
    renderExecutions({ executions: TWO_EXECUTIONS })

    await screen.findByRole('table')
    for (const button of screen.getAllByRole('button')) {
      expect(button.textContent).not.toMatch(/редакт|удалить|создать|изменить|повторить|достав/i)
    }
    expect(screen.queryByRole('checkbox')).not.toBeInTheDocument()
  })
})
