import { fireEvent, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { DEMO_USERS, meAuthenticated, stubFetchRoutes } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import { renderAppAt } from '../render-app'
import {
  historyEntry,
  historyPage,
  INITIATOR,
  listRequestUrls,
  searchParamOf,
  serverError,
  TASK_ID_1,
  TASK_ID_2,
  taskDetails,
  taskDetailsRoute,
  taskHistoryRoute,
} from '../initiator-tasks/helpers'

const MANAGER = DEMO_USERS.MANAGER
const DETAILS_PATH = `/api/tasks/${TASK_ID_1}`
const HISTORY_PATH = `/api/tasks/${TASK_ID_1}/history`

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

describe('manager-tasks: общая карточка задания руководителя на /tasks/:id', () => {
  it('показывает блоки карточки и инициатора без действия исправленной копии', async () => {
    stubFetchRoutes(
      meAuthenticated(MANAGER),
      taskDetailsRoute(TASK_ID_1, () =>
        jsonResponse(
          taskDetails({
            userStatus: 'ACTION_REQUIRED',
            requiredAction: {
              type: 'CORRECTED_COPY_REQUIRED',
              message: 'Внешний сервис отклонил содержимое: неверный формат описания',
            },
            actualResult: {
              outcome: 'FAILURE',
              payload: null,
              userMessage: 'Внешний сервис отклонил задание.',
            },
          }),
        ),
      ),
      taskHistoryRoute(TASK_ID_1),
    )

    renderAppAt(`/tasks/${TASK_ID_1}`)

    expect(await screen.findByRole('heading', { name: 'Выгрузка реестра' })).toBeInTheDocument()
    expect(screen.queryByText('Placeholder / Заглушка')).not.toBeInTheDocument()
    expect(screen.getByText(new RegExp(`Инициатор ${INITIATOR.login}`))).toBeInTheDocument()

    const actionBlock = screen.getByLabelText('Требуемое действие')
    const alert = within(actionBlock).getByRole('alert')
    expect(alert).toHaveTextContent('Требуется исправленная копия')
    expect(alert).toHaveTextContent('Внешний сервис отклонил содержимое: неверный формат описания')
    expect(alert).toHaveTextContent('Исправленную копию создаёт инициатор задания')
    expect(
      within(actionBlock).queryByRole('button', { name: 'Создать исправленную копию' }),
    ).not.toBeInTheDocument()

    const resultBlock = screen.getByLabelText('Фактический результат')
    expect(within(resultBlock).getByText('Исполнение завершилось ошибкой')).toBeInTheDocument()
    expect(screen.getByText('Приём ещё не подтверждён')).toBeInTheDocument()
  })

  it('ручное закрытие и успешный результат читаются без изменяющих действий', async () => {
    stubFetchRoutes(
      meAuthenticated(MANAGER),
      taskDetailsRoute(TASK_ID_1, () =>
        jsonResponse(
          taskDetails({
            userStatus: 'DONE',
            acceptance: { confirmed: true, confirmedAt: '2026-12-08T11:00:00Z' },
            actualResult: { outcome: 'SUCCESS', payload: { amount: 42 }, userMessage: null },
            manualClose: {
              closedBy: 'operator',
              closedAt: '2026-12-08T10:30:00Z',
              reason: 'Длительная недоступность внешнего сервиса',
            },
          }),
        ),
      ),
      taskHistoryRoute(TASK_ID_1),
    )

    renderAppAt(`/tasks/${TASK_ID_1}`)

    expect(await screen.findByText(/Приём подтверждён/)).toBeInTheDocument()
    expect(screen.getByText('Исполнение завершилось успешно')).toBeInTheDocument()
    const closeBlock = screen.getByLabelText('Ручное закрытие')
    expect(closeBlock).toHaveTextContent('Закрыто оператором operator')
    expect(closeBlock).toHaveTextContent('Причина: Длительная недоступность внешнего сервиса')
  })

  it('ссылка на исходное задание исправленной копии ведёт на его карточку', async () => {
    stubFetchRoutes(
      meAuthenticated(MANAGER),
      taskDetailsRoute(TASK_ID_1, () =>
        jsonResponse(taskDetails({ correctedFromTaskId: TASK_ID_2 })),
      ),
      taskHistoryRoute(TASK_ID_1),
    )

    renderAppAt(`/tasks/${TASK_ID_1}`)

    expect(await screen.findByRole('link', { name: TASK_ID_2 })).toHaveAttribute(
      'href',
      `/tasks/${TASK_ID_2}`,
    )
  })

  it('полная значимая история читается с пагинацией', async () => {
    const fetchMock = stubFetchRoutes(
      meAuthenticated(MANAGER),
      taskDetailsRoute(TASK_ID_1),
      taskHistoryRoute(TASK_ID_1, (url) =>
        jsonResponse(
          historyPage({
            content:
              searchParamOf(url, 'page') === '1'
                ? [
                    historyEntry({
                      at: '2026-12-08T12:00:00Z',
                      type: 'MANUAL_CLOSE',
                      author: 'operator',
                      message: 'Задание закрыто вручную',
                      reason: 'Недоступность внешнего сервиса',
                    }),
                  ]
                : [historyEntry()],
            page: Number(searchParamOf(url, 'page') ?? '0'),
            totalElements: 21,
            totalPages: 2,
          }),
        ),
      ),
    )

    renderAppAt(`/tasks/${TASK_ID_1}`)

    expect(await screen.findByRole('heading', { name: 'История задания' })).toBeInTheDocument()
    // Заголовок истории статичен: записи ждут фактической загрузки, иначе под
    // нагрузкой параллельного прогона возможна гонка с ответом сервера.
    expect(await screen.findByText('Задание создано')).toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Вперёд' }))

    expect(await screen.findByText('Ручное закрытие оператором')).toBeInTheDocument()
    expect(screen.getByText('Причина: Недоступность внешнего сервиса')).toBeInTheDocument()
    await waitFor(() => expect(historyUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(historyUrls(fetchMock)[1], 'page')).toBe('1')
  })

  it('ошибка карточки показывается явно с повтором', async () => {
    let attempts = 0
    const fetchMock = stubFetchRoutes(
      meAuthenticated(MANAGER),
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
    await waitFor(() =>
      expect(
        listRequestUrls(fetchMock).filter((url) => url === DETAILS_PATH),
      ).toHaveLength(2),
    )
  })

  it('ошибка истории не ломает блоки карточки', async () => {
    stubFetchRoutes(
      meAuthenticated(MANAGER),
      taskDetailsRoute(TASK_ID_1),
      taskHistoryRoute(TASK_ID_1, () => serverError('История временно недоступна')),
    )

    renderAppAt(`/tasks/${TASK_ID_1}`)

    expect(await screen.findByRole('heading', { name: 'Выгрузка реестра' })).toBeInTheDocument()
    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('История временно недоступна')
    expect(screen.getByText('Приём ещё не подтверждён')).toBeInTheDocument()
  })

  it('не содержит изменяющих действий: ни кнопок оператора, ни создания копии', async () => {
    stubFetchRoutes(
      meAuthenticated(MANAGER),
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

    renderAppAt(`/tasks/${TASK_ID_1}`)

    await screen.findByRole('heading', { name: 'Выгрузка реестра' })
    await screen.findByRole('heading', { name: 'История задания' })

    const buttonNames = screen.getAllByRole('button').map((button) => button.textContent)
    expect(buttonNames.sort()).toEqual(['Вперёд', 'Назад', 'Выйти'].sort())
    expect(
      screen.queryByRole('button', {
        name: /Создать|Повторить исполнение|Закрыть|Разрешить|Запустить|Отправить/,
      }),
    ).not.toBeInTheDocument()
    expect(screen.queryByRole('link', { name: /Создать|Новое задание/ })).not.toBeInTheDocument()
    const main = screen.getByRole('main')
    for (const link of within(main).queryAllByRole('link')) {
      expect(link.getAttribute('href')).toMatch(/^\/tasks\//)
    }
  })

  it('история и навигация карточки доступны с клавиатуры', async () => {
    stubFetchRoutes(
      meAuthenticated(MANAGER),
      taskDetailsRoute(TASK_ID_1, () =>
        jsonResponse(taskDetails({ correctedFromTaskId: TASK_ID_2 })),
      ),
      taskHistoryRoute(TASK_ID_1, () =>
        jsonResponse(historyPage({ totalElements: 21, totalPages: 2 })),
      ),
    )

    renderAppAt(`/tasks/${TASK_ID_1}`)

    await screen.findByRole('heading', { name: 'История задания' })
    const focusable = [
      screen.getByRole('link', { name: TASK_ID_2 }),
      screen.getByRole('button', { name: 'Вперёд' }),
    ]
    for (const element of focusable) {
      expect(element).not.toHaveAttribute('tabindex', '-1')
      element.focus()
      expect(element).toHaveFocus()
    }
    // Недоступная страница истории честно блокирует кнопку, а не прячет её.
    expect(screen.getByRole('button', { name: 'Назад' })).toBeDisabled()
  })
})
