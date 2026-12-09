import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AuthProvider } from '../../features/auth/AuthProvider'
import { OperatorTaskDetails } from '../../features/operator-tasks/OperatorTaskDetails'
import { InboundErrorDetailsPage } from '../../pages/InboundErrorDetailsPage'
import { InitiatorTaskNewPage } from '../../pages/InitiatorTaskNewPage'
import { loadDraft } from '../../features/initiator-draft/draft-storage'
import {
  DEMO_CREDENTIALS,
  DEMO_USERS,
  loginSucceedsFor,
  meAnonymous,
  meAuthenticated,
  stubFetchRoutes,
} from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import { renderAppAt } from '../render-app'
import {
  DRAFT_ID_1,
  idempotencyKeyOf,
  installFetchMock,
  postBodyOf,
  postCalls,
  stubRandomUUID,
} from '../initiator-draft/helpers'
import {
  OPERATOR,
  TASK_ID_1,
  operatorActionRequests,
  operatorTaskDetails,
  operatorTaskDetailsRoute,
  operatorTaskManualCloseRoute,
  operatorTaskOperationsRoute,
  operatorTaskResultsRoute,
  stubRandomUUID as stubOperatorRandomUUID,
} from '../operator-tasks/helpers'
import {
  ERROR_ID_1,
  inboundErrorActionRequests,
  inboundErrorDetails,
  inboundErrorDetailsRoute,
  inboundErrorResolveRoute,
  stubRandomUUID as stubInboundRandomUUID,
} from '../inbound-errors/helpers'
import { taskListRoute } from '../initiator-tasks/helpers'
import { operatorTaskListRoute } from '../operator-tasks/helpers'

const CLOSE_KEY_1 = '88888888-2222-4333-8444-555555555551'
const RESOLVE_KEY_1 = '88888888-2222-4333-8444-555555555551'

beforeEach(() => {
  localStorage.clear()
})

afterEach(() => {
  vi.unstubAllGlobals()
})

/**
 * Клавиатурные взаимодействия форм (П17.9): все значимые формы SPA являются
 * нативными <form> с обработчиком submit, поэтому Enter в поле отправляет ту же
 * команду, что и клик по кнопке. jsdom не эмулирует браузерную активацию Enter,
 * поэтому проверяется submit-семантика формы и фокусируемость элементов.
 */
describe('S06-WP06-04: клавиатурная отправка форм (П17.9)', () => {
  it('S06-WP06-04-04: форма входа отправляется submit-событием с теми же учётными данными', async () => {
    const fetchMock = stubFetchRoutes(
      meAnonymous(),
      loginSucceedsFor({ initiator: DEMO_USERS.INITIATOR }),
    )
    const view = renderAppAt('/login')
    await screen.findByRole('heading', { name: 'Вход в систему' })

    fireEvent.change(screen.getByLabelText('Логин'), { target: { value: DEMO_CREDENTIALS.INITIATOR.login } })
    fireEvent.change(screen.getByLabelText('Пароль'), { target: { value: DEMO_CREDENTIALS.INITIATOR.password } })
    fireEvent.submit(view.container.querySelector('form.login-form')!)

    expect(await screen.findByRole('heading', { name: 'Реестр заданий' })).toBeInTheDocument()
    expect(fetchMock).toHaveBeenCalledWith(
      '/api/auth/login',
      expect.objectContaining({
        method: 'POST',
        body: JSON.stringify(DEMO_CREDENTIALS.INITIATOR),
      }),
    )
  })

  it('S06-WP06-04-05: форма черновика отправляется submit-событием с ключом восстановленного черновика', async () => {
    const fetchMock = installFetchMock()
    stubRandomUUID(['key-1'])

    const view = render(
      <MemoryRouter initialEntries={[`/tasks/new?draftId=${DRAFT_ID_1}`]}>
        <Routes>
          <Route path="/tasks/new" element={<InitiatorTaskNewPage />} />
        </Routes>
      </MemoryRouter>,
    )
    await screen.findByLabelText('Название')
    expect(loadDraft('initiator', DRAFT_ID_1)).not.toBeNull()

    fireEvent.change(screen.getByLabelText('Название'), { target: { value: 'С клавиатуры' } })
    fireEvent.submit(view.container.querySelector('form.draft-form')!)

    await waitFor(() => expect(postCalls(fetchMock)).toHaveLength(1))
    expect(postBodyOf(postCalls(fetchMock)[0])).toMatchObject({ title: 'С клавиатуры', draftId: DRAFT_ID_1 })
    expect(idempotencyKeyOf(postCalls(fetchMock)[0])).toBe('key-1')
    expect(await screen.findByRole('heading', { name: 'Задание создано' })).toBeInTheDocument()
    expect(loadDraft('initiator', DRAFT_ID_1)).toBeNull()
  })

  it('S06-WP06-04-06: форма ручного закрытия оператора отправляется submit-событием с причиной и ключом', async () => {
    stubOperatorRandomUUID([CLOSE_KEY_1])
    const fetchMock = stubFetchRoutes(
      meAuthenticated(OPERATOR),
      operatorTaskDetailsRoute(TASK_ID_1, () => jsonResponse(operatorTaskDetails())),
      operatorTaskOperationsRoute(TASK_ID_1),
      operatorTaskResultsRoute(TASK_ID_1),
      operatorTaskManualCloseRoute(TASK_ID_1, () =>
        jsonResponse(operatorTaskDetails({ exchangeState: 'MANUALLY_CLOSED' })),
      ),
    )

    render(
      <MemoryRouter initialEntries={[`/operator/tasks/${TASK_ID_1}`]}>
        <OperatorTaskDetails businessTaskId={TASK_ID_1} />
      </MemoryRouter>,
    )

    const actions = await screen.findByLabelText('Действия оператора')
    fireEvent.click(within(actions).getByRole('button', { name: 'Считать выполненным' }))
    const form = await within(actions).findByLabelText('Ручное закрытие задания')

    fireEvent.change(within(form).getByLabelText(/Причина закрытия/), {
      target: { value: '  Инициатор отозвал задание  ' },
    })
    fireEvent.submit(form)

    await waitFor(() => expect(operatorActionRequests(fetchMock, 'manual-close')).toHaveLength(1))
    expect(operatorActionRequests(fetchMock, 'manual-close')[0]).toEqual({
      key: CLOSE_KEY_1,
      body: { reason: 'Инициатор отозвал задание' },
    })
  })

  it('S06-WP06-04-07: форма ручного разрешения входящей ошибки отправляется submit-событием', async () => {
    stubInboundRandomUUID([RESOLVE_KEY_1])
    const fetchMock = stubFetchRoutes(
      meAuthenticated(OPERATOR),
      inboundErrorDetailsRoute(ERROR_ID_1, () => jsonResponse(inboundErrorDetails())),
      inboundErrorResolveRoute(ERROR_ID_1, () => jsonResponse(inboundErrorDetails({ status: 'RESOLVED' }))),
    )

    render(
      <MemoryRouter initialEntries={[`/inbound-errors/${ERROR_ID_1}`]}>
        <AuthProvider>
          <Routes>
            <Route path="/inbound-errors/:id" element={<InboundErrorDetailsPage />} />
          </Routes>
        </AuthProvider>
      </MemoryRouter>,
    )

    const actions = await screen.findByLabelText('Действия оператора')
    fireEvent.click(within(actions).getByRole('button', { name: 'Отметить решённой' }))
    const form = await within(actions).findByLabelText('Ручное разрешение входящей ошибки')

    fireEvent.change(within(form).getByLabelText(/Причина решения/), {
      target: { value: '  Дубликат исправленного сообщения  ' },
    })
    fireEvent.submit(form)

    await waitFor(() => expect(inboundErrorActionRequests(fetchMock, 'resolve')).toHaveLength(1))
    expect(inboundErrorActionRequests(fetchMock, 'resolve')[0]).toEqual({
      key: RESOLVE_KEY_1,
      body: { reason: 'Дубликат исправленного сообщения' },
    })
  })

  it('S06-WP06-04-08: интерактивные элементы реестров инициатора и оператора фокусируемы', async () => {
    const cases = [
      {
        user: DEMO_USERS.INITIATOR,
        path: '/tasks',
        routes: [taskListRoute()],
      },
      {
        user: DEMO_USERS.OPERATOR,
        path: '/operator/tasks',
        routes: [operatorTaskListRoute()],
      },
    ]
    for (const { user, path, routes } of cases) {
      vi.unstubAllGlobals()
      stubFetchRoutes(meAuthenticated(user), ...routes)
      const view = renderAppAt(path)
      await screen.findByRole('heading')

      const interactive = Array.from(
        view.container.querySelectorAll<HTMLElement>('button, a[href], input, select, textarea'),
      ).filter((element) => !element.hasAttribute('disabled'))
      expect(interactive.length).toBeGreaterThan(0)
      for (const element of interactive) {
        element.focus()
        expect(document.activeElement).toBe(element)
      }
      view.unmount()
    }
  })
})
