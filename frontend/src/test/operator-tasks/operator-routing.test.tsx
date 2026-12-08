import { screen, waitFor } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { DEMO_USERS, meAnonymous, meAuthenticated, stubFetchRoutes } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import { renderAppAt } from '../render-app'
import {
  TASK_ID_1,
  inboundResultPage,
  operatorTaskDetails,
  operatorTaskDetailsRoute,
  operatorTaskListRoute,
  operatorTaskOperationsRoute,
  operatorTaskResultsRoute,
  searchParamOf,
} from './helpers'

function operatorListUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return fetchMock.mock.calls
    .map((call) => String(call[0]))
    .filter((url) => url.startsWith('/api/operator/tasks?'))
}

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('operator-tasks: маршруты и навигация оператора', () => {
  it('оператору /operator/tasks показывает реальный технический реестр', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(DEMO_USERS.OPERATOR), operatorTaskListRoute())
    renderAppAt('/operator/tasks')

    expect(await screen.findByRole('heading', { name: 'Технический реестр заданий' })).toBeInTheDocument()
    expect(screen.queryByText('Placeholder / Заглушка')).not.toBeInTheDocument()
    await waitFor(() => expect(operatorListUrls(fetchMock).length).toBeGreaterThan(0))
  })

  it('оператору /operator/tasks/problem-queue показывает очередь проблем с фильтром состояния', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(DEMO_USERS.OPERATOR), operatorTaskListRoute())
    renderAppAt('/operator/tasks/problem-queue')

    expect(await screen.findByRole('heading', { name: 'Очередь проблем' })).toBeInTheDocument()
    await waitFor(() => expect(operatorListUrls(fetchMock).length).toBeGreaterThan(0))
    expect(searchParamOf(operatorListUrls(fetchMock)[0], 'exchangeState')).toBe('ACTION_REQUIRED')
  })

  it('оператору /operator/tasks/:businessTaskId показывает техническую карточку с действиями', async () => {
    stubFetchRoutes(
      meAuthenticated(DEMO_USERS.OPERATOR),
      operatorTaskDetailsRoute(TASK_ID_1, () =>
        jsonResponse(operatorTaskDetails({ title: 'Задание из маршрута оператора' })),
      ),
      operatorTaskOperationsRoute(TASK_ID_1),
      operatorTaskResultsRoute(TASK_ID_1, () => jsonResponse(inboundResultPage())),
    )
    renderAppAt(`/operator/tasks/${TASK_ID_1}`)

    expect(await screen.findByRole('heading', { name: 'Задание из маршрута оператора' })).toBeInTheDocument()
    expect(screen.getByLabelText('Действия оператора')).toBeInTheDocument()
    expect(screen.queryByText('Placeholder / Заглушка')).not.toBeInTheDocument()
  })

  it('меню оператора ведёт на технический реестр и очередь проблем без создания задания', async () => {
    stubFetchRoutes(meAuthenticated(DEMO_USERS.OPERATOR), operatorTaskListRoute())
    renderAppAt('/operator/tasks')

    expect(await screen.findByRole('link', { name: 'Реестр заданий' })).toHaveAttribute(
      'href',
      '/operator/tasks',
    )
    expect(screen.getByRole('link', { name: 'Очередь проблем' })).toHaveAttribute(
      'href',
      '/operator/tasks/problem-queue',
    )
    expect(screen.queryByRole('link', { name: 'Создать задание' })).not.toBeInTheDocument()
  })

  it.each(['INITIATOR', 'MANAGER'] as const)(
    '%s на /operator/tasks получает экран запрета без запросов реестра оператора',
    async (role) => {
      const fetchMock = stubFetchRoutes(meAuthenticated(DEMO_USERS[role]))
      renderAppAt('/operator/tasks')

      expect(await screen.findByText('Доступ к этому разделу запрещён')).toBeInTheDocument()
      expect(operatorListUrls(fetchMock)).toHaveLength(0)
    },
  )

  it('анонимного посетителя /operator/tasks перенаправляет на вход', async () => {
    stubFetchRoutes(meAnonymous())
    renderAppAt('/operator/tasks')

    expect(await screen.findByRole('heading', { name: 'Вход в систему' })).toBeInTheDocument()
  })
})
