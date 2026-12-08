import { act, fireEvent, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { meAuthenticated, DEMO_USERS, stubFetchRoutes } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import { renderAppAt } from '../render-app'
import {
  INITIATOR,
  TASK_ID_1,
  listRequestUrls,
  searchParamOf,
  serverError,
  stubRandomUUID,
  taskDetails,
  taskDetailsRoute,
  taskHistoryRoute,
  historyEntry,
  historyPage,
} from './helpers'

const DETAILS_PATH = `/api/tasks/${TASK_ID_1}`
const HISTORY_PATH = `/api/tasks/${TASK_ID_1}/history`

function detailUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return listRequestUrls(fetchMock).filter((url) => url === DETAILS_PATH)
}

function historyUrls(fetchMock: ReturnType<typeof vi.fn>): string[] {
  return listRequestUrls(fetchMock).filter((url) => url.startsWith(`${HISTORY_PATH}?`))
}

beforeEach(() => {
  localStorage.clear()
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe('initiator-tasks: карточка собственного задания', () => {
  it('показывает три независимых блока: приём, требуемое действие, фактический результат', async () => {
    stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskDetailsRoute(TASK_ID_1),
      taskHistoryRoute(TASK_ID_1),
    )

    renderAppAt(`/tasks/${TASK_ID_1}`)

    expect(await screen.findByRole('heading', { name: 'Выгрузка реестра' })).toBeInTheDocument()
    expect(screen.getByText('Приём ещё не подтверждён')).toBeInTheDocument()
    expect(screen.getByText('Действий не требуется')).toBeInTheDocument()
    expect(screen.getByText('Фактический результат ещё не получен')).toBeInTheDocument()
    expect(screen.queryByText('Исполнение завершилось успешно')).not.toBeInTheDocument()
    expect(
      screen.queryByRole('button', { name: 'Создать исправленную копию' }),
    ).not.toBeInTheDocument()
  })

  it('зелёное «Выполнено» при подтверждённом приёме не скрывает постоянную ошибку содержимого', async () => {
    stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskDetailsRoute(TASK_ID_1, () =>
        jsonResponse(
          taskDetails({
            userStatus: 'DONE',
            acceptance: { confirmed: true, confirmedAt: '2026-12-08T11:00:00Z' },
            requiredAction: {
              type: 'CORRECTED_COPY_REQUIRED',
              message: 'Внешний сервис отклонил содержимое: неверный формат описания',
            },
            actualResult: {
              outcome: 'FAILURE',
              payload: null,
              userMessage: 'Внешний сервис отклонил задание. Создайте исправленную копию.',
            },
          }),
        ),
      ),
      taskHistoryRoute(TASK_ID_1),
    )

    renderAppAt(`/tasks/${TASK_ID_1}`)

    expect(await screen.findByText('Выполнено')).toBeInTheDocument()
    expect(screen.getByText(/Приём подтверждён/)).toBeInTheDocument()
    const actionBlock = screen.getByLabelText('Требуемое действие')
    const alert = within(actionBlock).getByRole('alert')
    expect(alert).toHaveTextContent('Требуется исправленная копия')
    expect(alert).toHaveTextContent('Внешний сервис отклонил содержимое: неверный формат описания')
    expect(within(actionBlock).getByRole('button', { name: 'Создать исправленную копию' })).toBeInTheDocument()
    const resultBlock = screen.getByLabelText('Фактический результат')
    expect(within(resultBlock).getByText('Исполнение завершилось ошибкой')).toBeInTheDocument()
    expect(
      within(resultBlock).getByText('Внешний сервис отклонил задание. Создайте исправленную копию.'),
    ).toBeInTheDocument()
  })

  it('успешный payload отображается безопасно как текст, без HTML-интерпретации', async () => {
    stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskDetailsRoute(TASK_ID_1, () =>
        jsonResponse(
          taskDetails({
            userStatus: 'DONE',
            acceptance: { confirmed: true, confirmedAt: '2026-12-08T11:00:00Z' },
            actualResult: {
              outcome: 'SUCCESS',
              payload: { amount: 42, note: '<b>важно</b>' },
              userMessage: null,
            },
          }),
        ),
      ),
      taskHistoryRoute(TASK_ID_1),
    )

    renderAppAt(`/tasks/${TASK_ID_1}`)

    const payload = await screen.findByText(/"amount": 42/)
    expect(payload.tagName).toBe('PRE')
    expect(payload.textContent).toContain('<b>важно</b>')
    expect(document.querySelector('script')).toBeNull()
  })

  it('исправленная копия открывает новый черновик с новым draftId и исходными полями', async () => {
    stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskDetailsRoute(TASK_ID_1, () =>
        jsonResponse(
          taskDetails({
            userStatus: 'ACTION_REQUIRED',
            requiredAction: { type: 'CORRECTED_COPY_REQUIRED', message: 'Нужна правка' },
            actualResult: { outcome: 'FAILURE', payload: null, userMessage: 'Отклонено' },
          }),
        ),
      ),
      taskHistoryRoute(TASK_ID_1),
    )
    stubRandomUUID(['copy-key'])

    renderAppAt(`/tasks/${TASK_ID_1}`)

    fireEvent.click(await screen.findByRole('button', { name: 'Создать исправленную копию' }))

    expect(await screen.findByRole('heading', { name: 'Новое задание' })).toBeInTheDocument()
    const note = await screen.findByRole('note')
    expect(note).toHaveTextContent(`Исправленная копия задания ${TASK_ID_1}`)
    expect(await screen.findByLabelText('Название')).toHaveValue('Выгрузка реестра')
    expect(await screen.findByLabelText('Описание')).toHaveValue('Сформировать выгрузку за месяц')
  })

  it('история показывает только записи API в человекочитаемом виде', async () => {
    stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskDetailsRoute(TASK_ID_1),
      taskHistoryRoute(TASK_ID_1, () =>
        jsonResponse(
          historyPage({
            content: [
              historyEntry(),
              historyEntry({
                at: '2026-12-08T11:00:00Z',
                type: 'ACCEPTANCE_CONFIRMED',
                author: 'SYSTEM',
                message: 'Приём задания подтверждён',
              }),
              historyEntry({
                at: '2026-12-08T12:00:00Z',
                type: 'CONTENT_ERROR',
                author: 'SYSTEM',
                message: 'Задание отклонено внешним сервисом',
                reason: 'Отказ валидации описания',
              }),
            ],
            totalElements: 3,
          }),
        ),
      ),
    )

    renderAppAt(`/tasks/${TASK_ID_1}`)

    expect(await screen.findByRole('heading', { name: 'История задания' })).toBeInTheDocument()
    // Заголовок истории статичен: записи ждут фактической загрузки, иначе под
    // нагрузкой параллельного прогона возможна гонка с ответом сервера.
    expect(await screen.findByText('Задание создано')).toBeInTheDocument()
    expect(screen.getByText('Приём подтверждён')).toBeInTheDocument()
    expect(screen.getByText('Постоянная ошибка содержимого')).toBeInTheDocument()
    expect(screen.getByText('Задание отклонено внешним сервисом')).toBeInTheDocument()
    expect(screen.getByText('Причина: Отказ валидации описания')).toBeInTheDocument()
    expect(screen.getByText('Источник: initiator')).toBeInTheDocument()
    expect(screen.getAllByText('Источник: SYSTEM')).toHaveLength(2)
  })

  it('ошибка истории не ломает блоки карточки, повтор и пагинация работают', async () => {
    let historyAttempts = 0
    const fetchMock = stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskDetailsRoute(TASK_ID_1),
      taskHistoryRoute(TASK_ID_1, () => {
        historyAttempts += 1
        if (historyAttempts === 1) {
          return serverError('История временно недоступна')
        }
        return jsonResponse(
          historyPage({
            content: [historyEntry()],
            page: historyAttempts >= 3 ? 1 : 0,
            totalElements: 21,
            totalPages: 2,
          }),
        )
      }),
    )

    renderAppAt(`/tasks/${TASK_ID_1}`)

    // Блоки карточки видны, пока история в ошибке.
    expect(await screen.findByText('Выгрузка реестра')).toBeInTheDocument()
    const historyAlert = await screen.findByRole('alert')
    expect(historyAlert).toHaveTextContent('История временно недоступна')
    expect(screen.getByText('Приём ещё не подтверждён')).toBeInTheDocument()

    // Повтор истории успешен.
    fireEvent.click(within(historyAlert).getByRole('button', { name: 'Повторить загрузку' }))
    expect(await screen.findByText('Задание создано')).toBeInTheDocument()
    await waitFor(() => expect(historyUrls(fetchMock)).toHaveLength(2))

    // Пагинация истории запрашивает вторую страницу.
    fireEvent.click(screen.getByRole('button', { name: 'Вперёд' }))
    await waitFor(() => expect(historyUrls(fetchMock)).toHaveLength(3))
    expect(searchParamOf(historyUrls(fetchMock)[2], 'page')).toBe('1')
  })

  it('ошибка карточки показывается явно с повтором', async () => {
    let attempts = 0
    const fetchMock = stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskDetailsRoute(TASK_ID_1, () => {
        attempts += 1
        return attempts === 1 ? serverError() : jsonResponse(taskDetails())
      }),
      taskHistoryRoute(TASK_ID_1),
    )

    renderAppAt(`/tasks/${TASK_ID_1}`)

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Внутренняя ошибка сервера')
    expect(screen.queryByRole('heading', { name: 'История задания' })).not.toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Повторить загрузку' }))

    expect(await screen.findByRole('heading', { name: 'Выгрузка реестра' })).toBeInTheDocument()
    await waitFor(() => expect(detailUrls(fetchMock)).toHaveLength(2))
  })

  it('короткий опрос карточки и истории останавливается после unmount', async () => {
    vi.useFakeTimers()
    const fetchMock = stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskDetailsRoute(TASK_ID_1),
      taskHistoryRoute(TASK_ID_1),
    )

    const view = renderAppAt(`/tasks/${TASK_ID_1}`)

    await act(async () => {
      await vi.advanceTimersByTimeAsync(0)
    })
    expect(detailUrls(fetchMock)).toHaveLength(1)
    expect(historyUrls(fetchMock)).toHaveLength(1)
    expect(screen.getByText('Приём ещё не подтверждён')).toBeInTheDocument()

    await act(async () => {
      await vi.advanceTimersByTimeAsync(5000)
    })
    expect(detailUrls(fetchMock)).toHaveLength(2)
    expect(historyUrls(fetchMock)).toHaveLength(2)

    view.unmount()
    await act(async () => {
      await vi.advanceTimersByTimeAsync(15000)
    })
    expect(detailUrls(fetchMock)).toHaveLength(2)
    expect(historyUrls(fetchMock)).toHaveLength(2)
  })

  it('OPERATOR на /tasks/:id видит честную заглушку без запроса карточки инициатора', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(DEMO_USERS.OPERATOR))

    renderAppAt(`/tasks/${TASK_ID_1}`)

    expect(await screen.findByRole('heading', { name: 'Карточка задания' })).toBeInTheDocument()
    expect(screen.getByText('Placeholder / Заглушка')).toBeInTheDocument()
    expect(screen.queryByText('Приём ещё не подтверждён')).not.toBeInTheDocument()
    expect(listRequestUrls(fetchMock)).toHaveLength(0)
  })

  it('MANAGER на /tasks/:id получает общую карточку без действий инициатора', async () => {
    stubFetchRoutes(
      meAuthenticated(DEMO_USERS.MANAGER),
      taskDetailsRoute(TASK_ID_1),
      taskHistoryRoute(TASK_ID_1),
    )

    renderAppAt(`/tasks/${TASK_ID_1}`)

    expect(await screen.findByRole('heading', { name: 'Выгрузка реестра' })).toBeInTheDocument()
    expect(screen.queryByText('Placeholder / Заглушка')).not.toBeInTheDocument()
    expect(
      screen.queryByRole('button', { name: 'Создать исправленную копию' }),
    ).not.toBeInTheDocument()
  })
})
