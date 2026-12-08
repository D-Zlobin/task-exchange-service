import { fireEvent, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { formatUtcAsLocal } from '../../api/datetime'
import { meAuthenticated, stubFetchRoutes } from '../auth-helpers'
import { renderAppAt } from '../render-app'
import { jsonResponse } from '../fetch-mock'
import {
  externalJournalUrls,
  externalOperationPage,
  externalOperationsRoute,
  externalReadError,
  externalResultsRoute,
  externalStateRoute,
  MANAGER,
  searchParamOf,
  TASK_ID_1,
} from '../external-service/helpers'

beforeEach(() => {
  localStorage.clear()
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe('manager-readonly: внешние журналы руководителя', () => {
  it('недоступность эмулятора на сводной странице показывается так же явно, как у оператора', async () => {
    stubFetchRoutes(
      meAuthenticated(MANAGER),
      externalStateRoute(() =>
        externalReadError('Эмулятор недоступен: соединение отклонено', '2026-12-08T09:55:00Z'),
      ),
    )

    renderAppAt('/external-service')

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Внешний сервис недоступен')
    expect(alert).toHaveTextContent('Эмулятор недоступен: соединение отклонено')
    expect(alert).toHaveTextContent(
      `Последнее успешное чтение: ${formatUtcAsLocal('2026-12-08T09:55:00Z')}`,
    )
    // Устаревшие счётчики не выдаются за актуальные.
    expect(screen.queryByLabelText('Независимые счётчики')).not.toBeInTheDocument()
  })

  it('недоступный журнал результатов не подменяется пустым и называет отсутствие успешных чтений', async () => {
    stubFetchRoutes(
      meAuthenticated(MANAGER),
      externalResultsRoute(() => externalReadError('Эмулятор недоступен', null)),
    )

    renderAppAt('/external-service/results')

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Внешний сервис недоступен')
    expect(alert).toHaveTextContent('Успешных чтений внешнего сервиса ещё не было.')
    expect(alert).not.toHaveTextContent('Последнее успешное чтение:')
    expect(screen.queryByText('Результатов пока нет')).not.toBeInTheDocument()
  })

  it('фильтры журнала операций отправляют контрактные параметры и сбрасывают страницу', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(MANAGER), externalOperationsRoute())

    renderAppAt('/external-service/operations?page=1')

    await screen.findByRole('list', { name: 'Внешние операции' })
    await waitFor(() =>
      expect(externalJournalUrls(fetchMock, '/api/external-service/operations')).toHaveLength(1),
    )
    expect(
      searchParamOf(externalJournalUrls(fetchMock, '/api/external-service/operations')[0], 'page'),
    ).toBe('1')

    fireEvent.change(screen.getByLabelText('Исход операции'), {
      target: { value: 'PERMANENT_REJECTION' },
    })
    fireEvent.change(screen.getByLabelText('Идентификатор задания (UUID)'), {
      target: { value: TASK_ID_1 },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Найти' }))

    await waitFor(() =>
      expect(
        externalJournalUrls(fetchMock, '/api/external-service/operations').length,
      ).toBeGreaterThanOrEqual(2),
    )
    const urls = externalJournalUrls(fetchMock, '/api/external-service/operations')
    const last = urls[urls.length - 1]
    expect(searchParamOf(last, 'outcome')).toBe('PERMANENT_REJECTION')
    expect(searchParamOf(last, 'businessTaskId')).toBe(TASK_ID_1)
    expect(searchParamOf(last, 'page')).toBe('0')
  })

  it('журнал операций доступен с клавиатуры: фильтры, ссылка задания и пагинация получают фокус', async () => {
    stubFetchRoutes(
      meAuthenticated(MANAGER),
      externalOperationsRoute(() =>
        jsonResponse(externalOperationPage({ totalElements: 21, totalPages: 2 })),
      ),
    )

    renderAppAt('/external-service/operations')

    const taskLink = await screen.findByRole('link', { name: TASK_ID_1 })
    const focusable = [
      screen.getByLabelText('Идентификатор задания (UUID)'),
      screen.getByLabelText('Исход операции'),
      screen.getByLabelText('Сортировка'),
      screen.getByRole('button', { name: 'Найти' }),
      taskLink,
      screen.getByRole('button', { name: 'Вперёд' }),
    ]
    for (const element of focusable) {
      expect(element).not.toHaveAttribute('tabindex', '-1')
      element.focus()
      expect(element).toHaveFocus()
    }
  })
})
