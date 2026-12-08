import { act, screen, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { meAuthenticated, methodUrl, stubFetchRoutes } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import { renderAppAt } from '../render-app'
import {
  INITIATOR,
  TASK_ID_1,
  historyEntry,
  historyPage,
  taskDetails,
  taskDetailsRoute,
  taskHistoryRoute,
} from './helpers'

/**
 * Матрица шага 3: раздельные блоки приёма, требуемого действия и фактического
 * результата. Пользовательский статус приходит из API; клиент не вычисляет его
 * из технических состояний и не выдаёт ожидание отправки за успех.
 */
describe('initiator-tasks: матрица статусов и фактического результата', () => {
  beforeEach(() => {
    localStorage.clear()
  })

  afterEach(() => {
    vi.useRealTimers()
    vi.unstubAllGlobals()
  })

  it('до приёма и результата статус «Отправляется» и не выглядит как успех', async () => {
    stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskDetailsRoute(TASK_ID_1),
      taskHistoryRoute(TASK_ID_1),
    )

    renderAppAt(`/tasks/${TASK_ID_1}`)

    expect(await screen.findByText('Отправляется')).toBeInTheDocument()
    expect(screen.getByText('Приём ещё не подтверждён')).toBeInTheDocument()
    expect(screen.getByText('Фактический результат ещё не получен')).toBeInTheDocument()
    expect(document.querySelector('.task-status--done')).toBeNull()
    expect(screen.queryByText('Выполнено')).toBeNull()
    expect(
      screen.queryByRole('button', { name: 'Создать исправленную копию' }),
    ).not.toBeInTheDocument()
  })

  it('фактический SUCCESS при потерянном ответе приёма даёт зелёное «Выполнено»', async () => {
    stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskDetailsRoute(TASK_ID_1, () =>
        jsonResponse(
          taskDetails({
            userStatus: 'DONE',
            acceptance: { confirmed: false, confirmedAt: null },
            actualResult: { outcome: 'SUCCESS', payload: { amount: 42 }, userMessage: null },
          }),
        ),
      ),
      taskHistoryRoute(TASK_ID_1),
    )

    renderAppAt(`/tasks/${TASK_ID_1}`)

    expect(await screen.findByText('Выполнено')).toBeInTheDocument()
    expect(screen.getByText('Приём ещё не подтверждён')).toBeInTheDocument()
    expect(
      screen.getByText(
        'Ответ о приёме не был получен; зелёный статус подтверждён фактическим результатом.',
      ),
    ).toBeInTheDocument()
    expect(screen.getByText(/"amount": 42/)).toBeInTheDocument()
    expect(screen.getByText('Исполнение завершилось успешно')).toBeInTheDocument()
  })

  it('постоянная ошибка до приёма показывает «Требуется моё действие»', async () => {
    stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskDetailsRoute(TASK_ID_1, () =>
        jsonResponse(
          taskDetails({
            userStatus: 'ACTION_REQUIRED',
            requiredAction: {
              type: 'CORRECTED_COPY_REQUIRED',
              message: 'Внешний сервис отклонил содержимое',
            },
            actualResult: { outcome: 'FAILURE', payload: null, userMessage: 'Отклонено' },
          }),
        ),
      ),
      taskHistoryRoute(TASK_ID_1),
    )

    renderAppAt(`/tasks/${TASK_ID_1}`)

    expect(await screen.findByText('Требуется моё действие')).toBeInTheDocument()
    expect(screen.getByText('Приём ещё не подтверждён')).toBeInTheDocument()
    const actionBlock = screen.getByLabelText('Требуемое действие')
    expect(within(actionBlock).getByRole('alert')).toHaveTextContent(
      'Требуется исправленная копия',
    )
    expect(document.querySelector('.task-status--done')).toBeNull()
  })

  it('зелёное «Выполнено» при приёме не откатывается поздней ошибкой исполнения', async () => {
    vi.useFakeTimers()
    let detailCalls = 0
    stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskDetailsRoute(TASK_ID_1, () => {
        detailCalls += 1
        if (detailCalls === 1) {
          return jsonResponse(
            taskDetails({
              userStatus: 'DONE',
              acceptance: { confirmed: true, confirmedAt: '2026-12-08T11:00:00Z' },
              actualResult: { outcome: 'SUCCESS', payload: { amount: 1 }, userMessage: null },
            }),
          )
        }
        return jsonResponse(
          taskDetails({
            userStatus: 'DONE',
            acceptance: { confirmed: true, confirmedAt: '2026-12-08T11:00:00Z' },
            actualResult: {
              outcome: 'FAILURE',
              payload: null,
              userMessage: 'Внешний сервис сообщил об ошибке исполнения.',
            },
          }),
        )
      }),
      taskHistoryRoute(TASK_ID_1),
    )

    renderAppAt(`/tasks/${TASK_ID_1}`)

    await act(async () => {
      await vi.advanceTimersByTimeAsync(0)
    })
    expect(screen.getByText('Выполнено')).toBeInTheDocument()
    expect(screen.getByText(/Приём подтверждён/)).toBeInTheDocument()
    expect(screen.getByText(/"amount": 1/)).toBeInTheDocument()

    await act(async () => {
      await vi.advanceTimersByTimeAsync(5000)
    })
    // Техническое событие обновляет фактический блок, но не откатывает приём.
    expect(detailCalls).toBe(2)
    expect(screen.getByText('Выполнено')).toBeInTheDocument()
    expect(screen.getByText('Исполнение завершилось ошибкой')).toBeInTheDocument()
    expect(screen.getByText('Внешний сервис сообщил об ошибке исполнения.')).toBeInTheDocument()
  })

  it('ошибка исполнения показывает понятное сообщение без stack trace и секретов', async () => {
    stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskDetailsRoute(TASK_ID_1, () =>
        jsonResponse(
          taskDetails({
            userStatus: 'DONE',
            acceptance: { confirmed: true, confirmedAt: '2026-12-08T11:00:00Z' },
            actualResult: {
              outcome: 'FAILURE',
              payload: null,
              userMessage: 'Обработка не выполнена: внешний сервис вернул ошибку.',
              // Технические поля, которых нет в контракте карточки инициатора.
              stackTrace: 'java.lang.NullPointerException at com.example.Secret',
              rawPayload: { auth: 'Basic c2VjcmV0', token: 'secret-token' },
            },
          }),
        ),
      ),
      taskHistoryRoute(TASK_ID_1),
    )

    renderAppAt(`/tasks/${TASK_ID_1}`)

    expect(
      await screen.findByText('Обработка не выполнена: внешний сервис вернул ошибку.'),
    ).toBeInTheDocument()
    expect(document.body.textContent).not.toContain('NullPointerException')
    expect(document.body.textContent).not.toContain('secret-token')
    expect(document.body.textContent).not.toContain('Basic c2VjcmV0')
  })

  it('ручное закрытие без приёма и результата показывает «Закрыто оператором»', async () => {
    stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskDetailsRoute(TASK_ID_1, () =>
        jsonResponse(
          taskDetails({
            userStatus: 'CLOSED_BY_OPERATOR',
            acceptance: { confirmed: false, confirmedAt: null },
            actualResult: { outcome: 'NOT_CONFIRMED', payload: null, userMessage: null },
            manualClose: {
              closedBy: 'operator',
              closedAt: '2026-12-08T12:30:00Z',
              reason: 'Задание дублирует заявку INC-42',
            },
          }),
        ),
      ),
      taskHistoryRoute(TASK_ID_1),
    )

    renderAppAt(`/tasks/${TASK_ID_1}`)

    expect(
      await screen.findByText('Закрыто оператором', { selector: '.task-status' }),
    ).toBeInTheDocument()
    expect(screen.queryByText('Выполнено')).toBeNull()
    expect(document.querySelector('.task-status--done')).toBeNull()
    expect(screen.getByText('Приём ещё не подтверждён')).toBeInTheDocument()
    expect(screen.getByText('Фактический результат ещё не получен')).toBeInTheDocument()
    const closeBlock = screen.getByLabelText('Ручное закрытие')
    expect(within(closeBlock).getByText(/Закрыто оператором operator/)).toBeInTheDocument()
    expect(
      within(closeBlock).getByText('Причина: Задание дублирует заявку INC-42'),
    ).toBeInTheDocument()
  })

  it('поздний результат после закрытия обновляет фактический блок и не удаляет закрытие', async () => {
    vi.useFakeTimers()
    let detailCalls = 0
    const closedTask = {
      userStatus: 'CLOSED_BY_OPERATOR',
      acceptance: { confirmed: false, confirmedAt: null },
      requiredAction: { type: 'NONE', message: null },
      actualResult: { outcome: 'NOT_CONFIRMED', payload: null, userMessage: null },
      manualClose: {
        closedBy: 'operator',
        closedAt: '2026-12-08T12:30:00Z',
        reason: 'Задание дублирует заявку INC-42',
      },
    }
    stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskDetailsRoute(TASK_ID_1, () => {
        detailCalls += 1
        return jsonResponse(
          taskDetails(
            detailCalls === 1
              ? closedTask
              : {
                  ...closedTask,
                  actualResult: { outcome: 'SUCCESS', payload: { amount: 7 }, userMessage: null },
                },
          ),
        )
      }),
      taskHistoryRoute(TASK_ID_1, () =>
        jsonResponse(
          historyPage({
            content: [
              historyEntry(),
              historyEntry({
                at: '2026-12-08T12:30:00Z',
                type: 'MANUAL_CLOSE',
                author: 'operator',
                message: 'Задание закрыто оператором',
                reason: 'Задание дублирует заявку INC-42',
              }),
            ],
            totalElements: 2,
          }),
        ),
      ),
    )

    renderAppAt(`/tasks/${TASK_ID_1}`)

    await act(async () => {
      await vi.advanceTimersByTimeAsync(0)
    })
    expect(screen.getByText('Закрыто оператором', { selector: '.task-status' })).toBeInTheDocument()
    expect(screen.getByText('Фактический результат ещё не получен')).toBeInTheDocument()
    expect(screen.getByText('Ручное закрытие оператором')).toBeInTheDocument()

    await act(async () => {
      await vi.advanceTimersByTimeAsync(5000)
    })
    // Поздний фактический успех обновил свой блок, но не закрытие и не историю.
    expect(detailCalls).toBe(2)
    expect(screen.getByText('Исполнение завершилось успешно')).toBeInTheDocument()
    expect(screen.getByText(/"amount": 7/)).toBeInTheDocument()
    expect(screen.getByText('Закрыто оператором', { selector: '.task-status' })).toBeInTheDocument()
    expect(screen.queryByText('Выполнено')).toBeNull()
    const closeBlock = screen.getByLabelText('Ручное закрытие')
    expect(
      within(closeBlock).getByText('Причина: Задание дублирует заявку INC-42'),
    ).toBeInTheDocument()
    expect(screen.getByText('Ручное закрытие оператором')).toBeInTheDocument()
  })

  it('показывает состояние загрузки карточки до ответа сервера', async () => {
    let resolveMe!: (response: Response) => void
    let resolveDetails!: (response: Response) => void
    let resolveHistory!: (response: Response) => void
    stubFetchRoutes(
      {
        match: methodUrl('GET', '/api/me'),
        respond: () =>
          new Promise<Response>((resolve) => {
            resolveMe = resolve
          }),
      },
      taskDetailsRoute(
        TASK_ID_1,
        () =>
          new Promise<Response>((resolve) => {
            resolveDetails = resolve
          }),
      ),
      taskHistoryRoute(
        TASK_ID_1,
        () =>
          new Promise<Response>((resolve) => {
            resolveHistory = resolve
          }),
      ),
    )

    renderAppAt(`/tasks/${TASK_ID_1}`)

    resolveMe(jsonResponse(INITIATOR))
    expect(await screen.findByText('Загрузка задания…')).toBeInTheDocument()
    expect(screen.queryByText('Загрузка истории…')).not.toBeInTheDocument()

    resolveDetails(jsonResponse(taskDetails()))
    expect(await screen.findByText('Загрузка истории…')).toBeInTheDocument()

    resolveHistory(jsonResponse(historyPage()))
    expect(await screen.findByRole('heading', { name: 'Выгрузка реестра' })).toBeInTheDocument()
  })

  it('пустая история показывает честное пустое состояние', async () => {
    stubFetchRoutes(
      meAuthenticated(INITIATOR),
      taskDetailsRoute(TASK_ID_1),
      taskHistoryRoute(TASK_ID_1, () =>
        jsonResponse(historyPage({ content: [], totalElements: 0, totalPages: 0 })),
      ),
    )

    renderAppAt(`/tasks/${TASK_ID_1}`)

    expect(await screen.findByText('Записей истории пока нет')).toBeInTheDocument()
    // Пустая история не скрывает блоки карточки.
    expect(screen.getByText('Приём ещё не подтверждён')).toBeInTheDocument()
  })
})
