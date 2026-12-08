import { screen } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { meAnonymous, meAuthenticated, DEMO_USERS, stubFetchRoutes } from './auth-helpers'
import { jsonResponse } from './fetch-mock'
import { renderAppAt } from './render-app'
import { TASK_ID_1, taskDetails, taskDetailsRoute, taskHistoryRoute, taskListRoute } from './initiator-tasks/helpers'
import {
  externalAuditRoute,
  externalExecutionsRoute,
  externalOperationsRoute,
  externalResultsRoute,
  externalStateRoute,
  externalTaskDetailsRoute,
  externalTaskListRoute,
  TASK_ID_1 as EXTERNAL_TASK_ID_1,
} from './external-service/helpers'

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('AppRoutes: ролевая навигация и защита маршрутов', () => {
  it('анонимного посетителя защищённый маршрут перенаправляет на вход', async () => {
    stubFetchRoutes(meAnonymous())
    renderAppAt('/tasks')

    expect(await screen.findByRole('heading', { name: 'Вход в систему' })).toBeInTheDocument()
  })

  it('корень перенаправляет вошедшего в реестр заданий', async () => {
    stubFetchRoutes(meAuthenticated(DEMO_USERS.INITIATOR), taskListRoute())
    renderAppAt('/')

    expect(await screen.findByRole('heading', { name: 'Реестр заданий' })).toBeInTheDocument()
  })

  it('вошедшему инициатору путь /reports/executions показывает собственный отчёт', async () => {
    stubFetchRoutes(
      meAuthenticated(DEMO_USERS.INITIATOR),
      {
        match: (url) => url.startsWith('/api/reports/executions?'),
        respond: () => jsonResponse({ content: [], page: 0, size: 20, totalElements: 0, totalPages: 0 }),
      },
    )
    renderAppAt('/reports/executions')

    expect(await screen.findByRole('heading', { name: 'Отчёт фактического успеха' })).toBeInTheDocument()
    expect(screen.queryByText('Placeholder / Заглушка')).not.toBeInTheDocument()
  })

  it('инициатору /tasks показывает реальный реестр без заглушки', async () => {
    stubFetchRoutes(meAuthenticated(DEMO_USERS.INITIATOR), taskListRoute())
    renderAppAt('/tasks')

    expect(await screen.findByRole('heading', { name: 'Реестр заданий' })).toBeInTheDocument()
    expect(screen.queryByText('Placeholder / Заглушка')).not.toBeInTheDocument()
  })

  it('инициатору /tasks/:businessTaskId показывает реальную карточку', async () => {
    stubFetchRoutes(
      meAuthenticated(DEMO_USERS.INITIATOR),
      taskDetailsRoute(TASK_ID_1, () => jsonResponse(taskDetails({ title: 'Задание из маршрута' }))),
      taskHistoryRoute(TASK_ID_1),
    )
    renderAppAt(`/tasks/${TASK_ID_1}`)

    expect(await screen.findByRole('heading', { name: 'Задание из маршрута' })).toBeInTheDocument()
    expect(screen.queryByText('Placeholder / Заглушка')).not.toBeInTheDocument()
  })

  it('инициатору /tasks/new открывает восстанавливаемый черновик', async () => {
    stubFetchRoutes(meAuthenticated(DEMO_USERS.INITIATOR))
    renderAppAt('/tasks/new')

    expect(await screen.findByRole('heading', { name: 'Новое задание' })).toBeInTheDocument()
    expect(await screen.findByLabelText('Название')).toBeInTheDocument()
    expect(screen.queryByText('Placeholder / Заглушка')).not.toBeInTheDocument()
  })

  it('карточка задания читает businessTaskId из адреса', async () => {
    const fetchMock = stubFetchRoutes(
      meAuthenticated(DEMO_USERS.INITIATOR),
      taskDetailsRoute(TASK_ID_1),
      taskHistoryRoute(TASK_ID_1),
    )
    renderAppAt(`/tasks/${TASK_ID_1}`)

    expect(await screen.findByRole('heading', { name: 'Выгрузка реестра' })).toBeInTheDocument()
    const requested = fetchMock.mock.calls.map((call) => String(call[0]))
    expect(requested).toContain(`/api/tasks/${TASK_ID_1}`)
    expect(requested.some((url) => url.startsWith(`/api/tasks/${TASK_ID_1}/history?`))).toBe(true)
  })

  it('оператор на /tasks и /tasks/:id видит честную заглушку, а не данные инициатора', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(DEMO_USERS.OPERATOR))
    renderAppAt('/tasks')

    expect(await screen.findByRole('heading', { name: 'Реестр заданий' })).toBeInTheDocument()
    expect(screen.getByText('Placeholder / Заглушка')).toBeInTheDocument()
    expect(
      fetchMock.mock.calls.some((call) => String(call[0]).startsWith('/api/tasks?')),
    ).toBe(false)

    renderAppAt(`/tasks/${TASK_ID_1}`)
    expect(await screen.findByRole('heading', { name: 'Карточка задания' })).toBeInTheDocument()
  })

  it('меню инициатора не содержит операторских разделов и входящих ошибок', async () => {
    stubFetchRoutes(meAuthenticated(DEMO_USERS.INITIATOR), taskListRoute())
    renderAppAt('/tasks')

    expect(await screen.findByRole('link', { name: 'Создать задание' })).toHaveAttribute('href', '/tasks/new')
    expect(screen.getByRole('link', { name: 'Новое задание' })).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Отчёты' })).toBeInTheDocument()
    expect(screen.queryByRole('link', { name: 'Входящие ошибки' })).not.toBeInTheDocument()
    expect(screen.queryByRole('link', { name: 'Внешний сервис' })).not.toBeInTheDocument()
  })

  it('меню оператора содержит операторские разделы без создания задания', async () => {
    stubFetchRoutes(meAuthenticated(DEMO_USERS.OPERATOR))
    renderAppAt('/tasks')

    expect(await screen.findByRole('link', { name: 'Входящие ошибки' })).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Внешний сервис' })).toBeInTheDocument()
    expect(screen.queryByRole('link', { name: 'Создать задание' })).not.toBeInTheDocument()
  })

  it('меню руководителя содержит только чтение', async () => {
    stubFetchRoutes(meAuthenticated(DEMO_USERS.MANAGER))
    renderAppAt('/tasks')

    expect(await screen.findByRole('link', { name: 'Входящие ошибки' })).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Внешний сервис' })).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Отчёты' })).toBeInTheDocument()
    expect(screen.queryByRole('link', { name: 'Создать задание' })).not.toBeInTheDocument()
  })

  it.each([
    ['OPERATOR', '/tasks/new'],
    ['MANAGER', '/tasks/new'],
    ['INITIATOR', '/inbound-errors'],
    ['INITIATOR', '/external-service'],
    ['INITIATOR', '/external-service/operations'],
  ] as const)('прямой запрещённый маршрут %s %s показывает экран запрета', async (role, path) => {
    stubFetchRoutes(meAuthenticated(DEMO_USERS[role]))
    renderAppAt(path)

    expect(await screen.findByText('Доступ к этому разделу запрещён')).toBeInTheDocument()
  })

  it('оператору подключён реестр входящих ошибок', async () => {
    stubFetchRoutes(
      meAuthenticated(DEMO_USERS.OPERATOR),
      {
        match: (url) => url.startsWith('/api/operator/inbound-errors?'),
        respond: () => jsonResponse({ content: [], page: 0, size: 20, totalElements: 0, totalPages: 0 }),
      },
    )
    renderAppAt('/inbound-errors')

    expect(await screen.findByRole('heading', { name: 'Входящие ошибки' })).toBeInTheDocument()
    expect(screen.queryByText('Placeholder / Заглушка')).not.toBeInTheDocument()
  })

  it('оператору и руководителю подключена сверка без заглушки', async () => {
    stubFetchRoutes(
      meAuthenticated(DEMO_USERS.MANAGER),
      {
        match: (url) => url.startsWith('/api/operator/reconciliation/runs?'),
        respond: () => jsonResponse({ content: [], page: 0, size: 20, totalElements: 0, totalPages: 0 }),
      },
    )
    renderAppAt('/reconciliation')

    expect(await screen.findByRole('heading', { name: 'Сверка результатов' })).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /запустить сверку/i })).not.toBeInTheDocument()
  })

  it('руководителю подключена сводная панель', async () => {
    stubFetchRoutes(
      meAuthenticated(DEMO_USERS.MANAGER),
      {
        match: (url) => url === '/api/dashboard',
        respond: () => jsonResponse({
          totalTasks: 0,
          pendingTasks: 0,
          actionRequiredTasks: 0,
          manuallyClosedTasks: 0,
          succeededTasks: 0,
          executionErrorTasks: 0,
        }),
      },
    )
    renderAppAt('/dashboard')

    expect(await screen.findByRole('heading', { name: 'Сводная панель' })).toBeInTheDocument()
    expect(screen.queryByText('Placeholder / Заглушка')).not.toBeInTheDocument()
  })

  it.each([
    ['/external-service', 'Внешний сервис'],
    ['/external-service/tasks', 'Внешние задания'],
    ['/external-service/operations', 'Внешние операции'],
    ['/external-service/executions', 'Внешние исполнения'],
    ['/external-service/results', 'Внешние результаты'],
    ['/external-service/audit', 'Внешний аудит'],
  ] as const)('оператору путь %s показывает реальный раздел «%s» без заглушки', async (path, heading) => {
    stubFetchRoutes(
      meAuthenticated(DEMO_USERS.OPERATOR),
      externalStateRoute(),
      externalTaskListRoute(),
      externalOperationsRoute(),
      externalExecutionsRoute(),
      externalResultsRoute(),
      externalAuditRoute(),
    )
    renderAppAt(path)

    expect(await screen.findByRole('heading', { name: heading })).toBeInTheDocument()
    expect(screen.queryByText('Placeholder / Заглушка')).not.toBeInTheDocument()
  })

  it('оператору подключена внешняя карточка задания', async () => {
    stubFetchRoutes(
      meAuthenticated(DEMO_USERS.OPERATOR),
      externalTaskDetailsRoute(EXTERNAL_TASK_ID_1),
    )
    renderAppAt(`/external-service/tasks/${EXTERNAL_TASK_ID_1}`)

    expect(await screen.findByRole('heading', { name: 'Выгрузка реестра контрагентов' })).toBeInTheDocument()
    expect(screen.queryByText('Placeholder / Заглушка')).not.toBeInTheDocument()
  })

  it('руководителю доступен внешний сервис только для чтения', async () => {
    stubFetchRoutes(meAuthenticated(DEMO_USERS.MANAGER), externalStateRoute())
    renderAppAt('/external-service')

    expect(await screen.findByRole('heading', { name: 'Внешний сервис' })).toBeInTheDocument()
    // Заголовок страницы статичен; счётчики ждут фактического ответа прокси.
    expect(await screen.findByLabelText('Независимые счётчики')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /сменить пресет|доставить|создать/i })).not.toBeInTheDocument()
  })

  it('неизвестный адрес показывает заглушку «Страница не найдена»', async () => {
    stubFetchRoutes(meAuthenticated(DEMO_USERS.INITIATOR))
    renderAppAt('/no-such-page')

    expect(await screen.findByRole('heading', { name: 'Страница не найдена' })).toBeInTheDocument()
  })
})
