import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AuthProvider } from '../../features/auth/AuthProvider'
import { ReconciliationPage } from '../../pages/ReconciliationPage'
import { meAuthenticated, stubFetchRoutes } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import {
  discrepancy,
  historyUrls,
  lastRunUrls,
  MANAGER,
  manualRunRequests,
  OPERATOR,
  reconciliationActionError,
  reconciliationRequestUrls,
  reconciliationRun,
  reconciliationRunPage,
  reconciliationRunPostRoute,
  reconciliationRunsRoute,
  reconciliationServerError,
  RESULT_ID_1,
  RESULT_ID_2,
  RUN_ID_2,
  searchParamOf,
  TASK_ID_1,
  TASK_ID_2,
} from './helpers'

function renderReconciliation(initialEntry = '/reconciliation') {
  return render(
    <MemoryRouter initialEntries={[initialEntry]}>
      <AuthProvider>
        <Routes>
          <Route path="/reconciliation" element={<ReconciliationPage />} />
        </Routes>
      </AuthProvider>
    </MemoryRouter>,
  )
}

function lastRunRegion() {
  return screen.findByRole('region', { name: 'Последний запуск сверки' })
}

function historyRegion() {
  return screen.findByRole('region', { name: 'История запусков сверки' })
}

beforeEach(() => {
  localStorage.clear()
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe('reconciliation: последний запуск и история', () => {
  it('загружает последний запуск и историю: статус, курсор, счётчики и расхождения', async () => {
    const fetchMock = stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reconciliationRunsRoute(() =>
        jsonResponse(
          reconciliationRunPage({
            content: [
              reconciliationRun({
                status: 'COMPLETED',
                cursor: '120',
                fetchedResults: 7,
                discrepancies: [
                  discrepancy(),
                  discrepancy({
                    type: 'OUTCOME_MISMATCH',
                    businessTaskId: TASK_ID_2,
                    resultId: RESULT_ID_2,
                    detail: 'В эмуляторе успех, в основном приложении ошибка исполнения',
                  }),
                ],
              }),
            ],
          }),
        ),
      ),
    )

    renderReconciliation()

    expect(await screen.findByRole('heading', { name: 'Сверка результатов' })).toBeInTheDocument()

    const last = await lastRunRegion()
    expect(await within(last).findByText('Завершена')).toBeInTheDocument()
    expect(within(last).getByText('Курсор')).toBeInTheDocument()
    expect(within(last).getByText('120')).toBeInTheDocument()
    expect(within(last).getByText('Прочитано результатов')).toBeInTheDocument()
    expect(within(last).getByText('7')).toBeInTheDocument()
    expect(
      within(last).getByText('Результат эмулятора не записан основным приложением'),
    ).toBeInTheDocument()
    expect(
      within(last).getByText('Расхождение фактического исхода между системами'),
    ).toBeInTheDocument()
    expect(within(last).getByText(`Задание ${TASK_ID_1}`)).toBeInTheDocument()
    expect(within(last).getByText(`Результат ${RESULT_ID_1}`)).toBeInTheDocument()
    expect(
      within(last).getByText('В эмуляторе успех, в основном приложении ошибка исполнения'),
    ).toBeInTheDocument()

    const history = await historyRegion()
    expect(await within(history).findByRole('list', { name: 'Запуски сверки' })).toBeInTheDocument()
    expect(within(history).getByText('Курсор: 120')).toBeInTheDocument()
    expect(within(history).getByText('Прочитано результатов: 7')).toBeInTheDocument()

    // Экран явно отличает сверку от ручной доставки результатов владельцем.
    expect(
      screen.getByText(/не заменяет и не дублирует ручную доставку результатов владельцем/),
    ).toBeInTheDocument()
    // API не содержит состояния «решено» для расхождений — UI его не выдумывает.
    expect(screen.queryByText(/Решено|Отметить решённой/i)).not.toBeInTheDocument()

    await waitFor(() => expect(lastRunUrls(fetchMock)).toHaveLength(1))
    expect(searchParamOf(lastRunUrls(fetchMock)[0], 'sort')).toBe('startedAt,desc')
    expect(searchParamOf(lastRunUrls(fetchMock)[0], 'page')).toBe('0')
    await waitFor(() => expect(historyUrls(fetchMock)).toHaveLength(1))
    expect(searchParamOf(historyUrls(fetchMock)[0], 'sort')).toBe('startedAt,desc')
    expect(searchParamOf(historyUrls(fetchMock)[0], 'page')).toBe('0')
    expect(searchParamOf(historyUrls(fetchMock)[0], 'size')).toBe('20')
  })

  it('показывает подписи всех типов расхождений и статусов запуска', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reconciliationRunsRoute(() =>
        jsonResponse(
          reconciliationRunPage({
            content: [
              reconciliationRun({
                status: 'FAILED',
                finishedAt: null,
                discrepancies: [
                  discrepancy({ businessTaskId: null, resultId: null }),
                  discrepancy({
                    type: 'OUTCOME_MISMATCH',
                    businessTaskId: null,
                    resultId: null,
                    detail: 'Исходы различаются',
                  }),
                  discrepancy({
                    type: 'EXECUTION_COUNT_MISMATCH',
                    businessTaskId: null,
                    resultId: null,
                    detail: 'Исполнений 1, операций доставки 3',
                  }),
                ],
              }),
            ],
          }),
        ),
      ),
    )

    renderReconciliation()

    const last = await lastRunRegion()
    expect(await within(last).findByText('Завершилась ошибкой')).toBeInTheDocument()
    expect(
      within(last).getByText('Расхождение числа бизнес-исполнений и операций доставки'),
    ).toBeInTheDocument()
    expect(within(last).getByText('Исполнений 1, операций доставки 3')).toBeInTheDocument()
    // Без ссылок на задание/результат идентификаторы не выдумываются.
    expect(within(last).queryByText(/^Задание [0-9a-f]/)).not.toBeInTheDocument()
    expect(within(last).queryByText(/^Результат [0-9a-f]/)).not.toBeInTheDocument()
  })

  it('запуск без расхождений показывает явное отсутствие расхождений', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reconciliationRunsRoute(() => jsonResponse(reconciliationRunPage())),
    )

    renderReconciliation()

    const last = await lastRunRegion()
    expect(await within(last).findByText('Расхождений не найдено.')).toBeInTheDocument()
    expect(within(last).getByText('Расхождений')).toBeInTheDocument()
    expect(within(last).getByText('0')).toBeInTheDocument()
  })

  it('пагинация истории запрашивает следующую страницу', async () => {
    const fetchMock = stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reconciliationRunsRoute((url) =>
        jsonResponse(
          reconciliationRunPage({
            page: Number(searchParamOf(url, 'page') ?? '0'),
            totalElements: 21,
            totalPages: 2,
          }),
        ),
      ),
    )

    renderReconciliation()

    const history = await historyRegion()
    expect(await within(history).findByRole('button', { name: 'Назад' })).toBeDisabled()
    fireEvent.click(within(history).getByRole('button', { name: 'Вперёд' }))

    await waitFor(() => expect(historyUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(historyUrls(fetchMock)[1], 'page')).toBe('1')
    // После смены страницы секция пересоздаётся — регион запрашивается заново.
    const updatedHistory = await historyRegion()
    await waitFor(() =>
      expect(within(updatedHistory).getByRole('button', { name: 'Назад' })).toBeEnabled(),
    )
  })

  it('сортировка истории отправляет sort и сбрасывает страницу', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), reconciliationRunsRoute())

    renderReconciliation('/reconciliation?page=1')

    await waitFor(() => expect(historyUrls(fetchMock)).toHaveLength(1))
    fireEvent.change(await screen.findByLabelText('Сортировка'), { target: { value: 'startedAt,asc' } })

    await waitFor(() => expect(historyUrls(fetchMock)).toHaveLength(2))
    expect(searchParamOf(historyUrls(fetchMock)[1], 'sort')).toBe('startedAt,asc')
    expect(searchParamOf(historyUrls(fetchMock)[1], 'page')).toBe('0')
  })

  it('восстанавливает сортировку и страницу из query-строки адреса', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), reconciliationRunsRoute())

    renderReconciliation('/reconciliation?sort=startedAt,asc&page=1')

    expect(await screen.findByLabelText('Сортировка')).toHaveValue('startedAt,asc')
    await waitFor(() => expect(historyUrls(fetchMock)).toHaveLength(1))
    expect(searchParamOf(historyUrls(fetchMock)[0], 'sort')).toBe('startedAt,asc')
    expect(searchParamOf(historyUrls(fetchMock)[0], 'page')).toBe('1')
    // Последний запуск не зависит от параметров истории.
    await waitFor(() => expect(lastRunUrls(fetchMock)).toHaveLength(1))
    expect(searchParamOf(lastRunUrls(fetchMock)[0], 'sort')).toBe('startedAt,desc')
    expect(searchParamOf(lastRunUrls(fetchMock)[0], 'page')).toBe('0')
  })

  it('недопустимые параметры адреса опускаются к значениям по умолчанию', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), reconciliationRunsRoute())

    renderReconciliation('/reconciliation?sort=startedAt,desc;drop&page=-3')

    await waitFor(() => expect(historyUrls(fetchMock)).toHaveLength(1))
    expect(searchParamOf(historyUrls(fetchMock)[0], 'sort')).toBe('startedAt,desc')
    expect(searchParamOf(historyUrls(fetchMock)[0], 'page')).toBe('0')
    expect(await screen.findByLabelText('Сортировка')).toHaveValue('startedAt,desc')
  })

  it('пустая история и отсутствие последнего запуска показывают пустые состояния', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reconciliationRunsRoute(() =>
        jsonResponse(reconciliationRunPage({ content: [], totalElements: 0, totalPages: 0 })),
      ),
    )

    renderReconciliation()

    const emptyStates = await screen.findAllByText('Запусков сверки пока не было')
    expect(emptyStates).toHaveLength(2)
    expect(
      screen.getByText(/после автоматической сверки или ручного запуска оператором/),
    ).toBeInTheDocument()
    expect(screen.getByText(/после первого автоматического или ручного запуска/)).toBeInTheDocument()
  })

  it('ошибка загрузки истории показывается явно и повторная попытка перечитывает её', async () => {
    let historyAttempts = 0
    const fetchMock = stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reconciliationRunsRoute((url) => {
        if (searchParamOf(url, 'size') === '1') {
          return jsonResponse(reconciliationRunPage({ size: 1 }))
        }
        historyAttempts += 1
        return historyAttempts === 1
          ? reconciliationServerError()
          : jsonResponse(reconciliationRunPage())
      }),
    )

    renderReconciliation()

    const history = await historyRegion()
    const alert = await within(history).findByRole('alert')
    expect(alert).toHaveTextContent('Внутренняя ошибка сервера')
    expect(within(history).queryByText('Запусков сверки пока не было')).not.toBeInTheDocument()
    // Ошибка истории не скрывает успешно загруженный последний запуск.
    expect(await within(await lastRunRegion()).findByText('Завершена')).toBeInTheDocument()

    fireEvent.click(within(history).getByRole('button', { name: 'Повторить загрузку' }))

    await waitFor(() =>
      expect(within(history).getByRole('list', { name: 'Запуски сверки' })).toBeInTheDocument(),
    )
    await waitFor(() => expect(historyUrls(fetchMock)).toHaveLength(2))
  })

  it('сетевой сбой не подменяется пустой историей', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reconciliationRunsRoute((url) =>
        searchParamOf(url, 'size') === '1'
          ? jsonResponse(reconciliationRunPage({ size: 1 }))
          : Promise.reject(new TypeError('fetch failed')),
      ),
    )

    renderReconciliation()

    const history = await historyRegion()
    const alert = await within(history).findByRole('alert')
    expect(alert).toHaveTextContent('Сбой связи с сервером')
    expect(alert).toHaveTextContent('Проверьте соединение и повторите попытку.')
    expect(within(history).queryByText('Запусков сверки пока не было')).not.toBeInTheDocument()
  })

  it('короткий опрос обновляет последний запуск и историю и останавливается после unmount', async () => {
    vi.useFakeTimers()
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), reconciliationRunsRoute())

    const view = renderReconciliation()

    await act(async () => {
      await vi.advanceTimersByTimeAsync(0)
    })
    expect(lastRunUrls(fetchMock)).toHaveLength(1)
    expect(historyUrls(fetchMock)).toHaveLength(1)

    await act(async () => {
      await vi.advanceTimersByTimeAsync(5000)
    })
    expect(lastRunUrls(fetchMock)).toHaveLength(2)
    expect(historyUrls(fetchMock)).toHaveLength(2)

    view.unmount()
    await act(async () => {
      await vi.advanceTimersByTimeAsync(15000)
    })
    expect(lastRunUrls(fetchMock)).toHaveLength(2)
    expect(historyUrls(fetchMock)).toHaveLength(2)
  })
})

describe('reconciliation: ручной запуск оператором', () => {
  it('оператор запускает сверку: POST без ключа и тела, результат и обновление списков', async () => {
    const fetchMock = stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reconciliationRunsRoute(),
      reconciliationRunPostRoute(() =>
        jsonResponse(
          reconciliationRun({
            runId: RUN_ID_2,
            fetchedResults: 3,
            discrepancies: [discrepancy()],
          }),
          202,
        ),
      ),
    )

    renderReconciliation()

    fireEvent.click(await screen.findByRole('button', { name: 'Запустить сверку' }))

    const completed = await screen.findByText(/прочитано результатов: 3; расхождений: 1/)
    expect(completed).toHaveTextContent('Завершена')

    const requests = manualRunRequests(fetchMock)
    expect(requests).toHaveLength(1)
    expect(requests[0].idempotencyKey).toBeNull()
    expect(requests[0].body).toBeNull()

    // После запуска перечитываются и последний запуск, и история.
    await waitFor(() => expect(lastRunUrls(fetchMock)).toHaveLength(2))
    await waitFor(() => expect(historyUrls(fetchMock)).toHaveLength(2))
  })

  it('повторный клик до ответа сервера не отправляет второй запуск', async () => {
    let resolvePost: ((response: Response) => void) | null = null
    const gate = new Promise<Response>((resolve) => {
      resolvePost = resolve
    })
    const fetchMock = stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reconciliationRunsRoute(),
      reconciliationRunPostRoute(() => gate),
    )

    renderReconciliation()

    const button = await screen.findByRole('button', { name: 'Запустить сверку' })
    fireEvent.click(button)
    expect(await screen.findByRole('button', { name: 'Сверка выполняется…' })).toBeDisabled()
    fireEvent.click(screen.getByRole('button', { name: 'Сверка выполняется…' }))

    expect(manualRunRequests(fetchMock)).toHaveLength(1)

    resolvePost!(jsonResponse(reconciliationRun({ runId: RUN_ID_2 }), 202))
    expect(await screen.findByText(/расхождений: 0/)).toBeInTheDocument()
    expect(manualRunRequests(fetchMock)).toHaveLength(1)
  })

  it('конфликт параллельного запуска показывается явно и кнопка остаётся доступной', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reconciliationRunsRoute(),
      reconciliationRunPostRoute(() =>
        reconciliationActionError(
          409,
          'CONFLICT',
          'Сверка уже выполняется другим запуском; повторите позже',
        ),
      ),
    )

    renderReconciliation()

    fireEvent.click(await screen.findByRole('button', { name: 'Запустить сверку' }))

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Не удалось запустить сверку')
    expect(alert).toHaveTextContent('Сверка уже выполняется другим запуском; повторите позже')
    expect(alert).toHaveTextContent('Код ошибки: CONFLICT')
    expect(screen.getByRole('button', { name: 'Запустить сверку' })).toBeEnabled()
    // История при этом остаётся на экране.
    await waitFor(() =>
      expect(
        within(screen.getByRole('region', { name: 'История запусков сверки' })).getByRole('list', {
          name: 'Запуски сверки',
        }),
      ).toBeInTheDocument(),
    )
  })

  it('серверная ошибка запуска показывается явно и не ломает экран', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reconciliationRunsRoute(),
      reconciliationRunPostRoute(() =>
        reconciliationActionError(500, 'INTERNAL_ERROR', 'Внутренняя ошибка сервера'),
      ),
    )

    renderReconciliation()

    fireEvent.click(await screen.findByRole('button', { name: 'Запустить сверку' }))

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Не удалось запустить сверку')
    expect(alert).toHaveTextContent('Внутренняя ошибка сервера')
    expect(screen.queryByText(/прочитано результатов/)).not.toBeInTheDocument()
    expect(await within(await lastRunRegion()).findByText('Завершена')).toBeInTheDocument()
  })

  it('сетевой сбой запуска показывает ошибку связи', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      reconciliationRunsRoute(),
      reconciliationRunPostRoute(() => Promise.reject(new TypeError('fetch failed'))),
    )

    renderReconciliation()

    fireEvent.click(await screen.findByRole('button', { name: 'Запустить сверку' }))

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Не удалось запустить сверку')
    expect(alert).toHaveTextContent('Проверьте соединение и повторите попытку.')
  })

  it('руководитель читает историю без действия ручного запуска', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(MANAGER), reconciliationRunsRoute())

    renderReconciliation()

    expect(await screen.findByRole('heading', { name: 'Сверка результатов' })).toBeInTheDocument()
    expect(await within(await lastRunRegion()).findByText('Завершена')).toBeInTheDocument()
    expect(
      await within(await historyRegion()).findByRole('list', { name: 'Запуски сверки' }),
    ).toBeInTheDocument()

    expect(screen.queryByRole('button', { name: 'Запустить сверку' })).not.toBeInTheDocument()
    expect(screen.queryByRole('region', { name: 'Ручной запуск сверки' })).not.toBeInTheDocument()

    await waitFor(() => expect(reconciliationRequestUrls(fetchMock)).toHaveLength(2))
    expect(manualRunRequests(fetchMock)).toHaveLength(0)
  })
})