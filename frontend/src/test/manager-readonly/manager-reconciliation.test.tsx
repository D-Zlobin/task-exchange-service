import { fireEvent, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { meAuthenticated, stubFetchRoutes } from '../auth-helpers'
import { renderAppAt } from '../render-app'
import { jsonResponse } from '../fetch-mock'
import {
  historyUrls,
  MANAGER,
  manualRunRequests,
  reconciliationRunPage,
  reconciliationRunsRoute,
  reconciliationServerError,
  searchParamOf,
} from '../reconciliation/helpers'

beforeEach(() => {
  localStorage.clear()
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe('manager-readonly: сверка результатов для руководителя', () => {
  it('история сверок читается без ручного запуска и доступна с клавиатуры', async () => {
    const fetchMock = stubFetchRoutes(
      meAuthenticated(MANAGER),
      reconciliationRunsRoute((url) =>
        jsonResponse(
          reconciliationRunPage({
            page: Number(searchParamOf(url, 'page') ?? '0'),
            totalElements: 41,
            totalPages: 3,
          }),
        ),
      ),
    )

    renderAppAt('/reconciliation?page=1')

    expect(await screen.findByRole('heading', { name: 'Сверка результатов' })).toBeInTheDocument()
    expect(await screen.findByRole('list', { name: 'Запуски сверки' })).toBeInTheDocument()

    // Ни кнопки, ни региона ручного запуска; POST запуска не отправляется.
    expect(screen.queryByRole('button', { name: /запустить сверку/i })).not.toBeInTheDocument()
    expect(screen.queryByRole('region', { name: 'Ручной запуск сверки' })).not.toBeInTheDocument()
    expect(manualRunRequests(fetchMock)).toEqual([])

    const focusable = [
      screen.getByLabelText('Сортировка'),
      screen.getByRole('button', { name: 'Назад' }),
      screen.getByRole('button', { name: 'Вперёд' }),
    ]
    for (const element of focusable) {
      expect(element).not.toHaveAttribute('tabindex', '-1')
      element.focus()
      expect(element).toHaveFocus()
    }
  })

  it('сортировка истории отправляет контрактный параметр и сбрасывает страницу', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(MANAGER), reconciliationRunsRoute())

    renderAppAt('/reconciliation?page=1')

    await screen.findByRole('list', { name: 'Запуски сверки' })
    fireEvent.change(screen.getByLabelText('Сортировка'), { target: { value: 'startedAt,asc' } })

    await waitFor(() => {
      const urls = historyUrls(fetchMock)
      const last = urls[urls.length - 1]
      expect(searchParamOf(last, 'sort')).toBe('startedAt,asc')
      // Смена сортировки сбрасывает страницу истории на первую.
      expect(searchParamOf(last, 'page')).toBe('0')
    })
    expect(manualRunRequests(fetchMock)).toEqual([])
  })

  it('ошибка чтения истории показывается явно, не подменяется пустым состоянием и перечитывается', async () => {
    let historyAttempts = 0
    const fetchMock = stubFetchRoutes(
      meAuthenticated(MANAGER),
      reconciliationRunsRoute((url) => {
        // Падает только история (size=20); последний запуск читается успешно.
        if (searchParamOf(url, 'size') === '20') {
          historyAttempts += 1
          return historyAttempts === 1
            ? reconciliationServerError('Журнал сверок недоступен')
            : jsonResponse(reconciliationRunPage())
        }
        return jsonResponse(reconciliationRunPage())
      }),
    )

    renderAppAt('/reconciliation')

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Не удалось загрузить данные')
    expect(alert).toHaveTextContent('Журнал сверок недоступен')
    expect(screen.queryByText('Запусков сверки пока не было')).not.toBeInTheDocument()

    fireEvent.click(within(alert).getByRole('button', { name: 'Повторить загрузку' }))

    expect(await screen.findByRole('list', { name: 'Запуски сверки' })).toBeInTheDocument()
    expect(historyAttempts).toBe(2)
    expect(manualRunRequests(fetchMock)).toEqual([])
  })
})
