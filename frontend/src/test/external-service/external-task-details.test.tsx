import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { formatUtcAsLocal } from '../../api/datetime'
import { AuthProvider } from '../../features/auth/AuthProvider'
import { ExternalServiceTaskDetailsPage } from '../../pages/ExternalServiceTaskDetailsPage'
import { meAuthenticated, stubFetchRoutes } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import {
  externalReadError,
  externalTaskDetails,
  externalTaskDetailsRoute,
  MANAGER,
  OPERATOR,
  TASK_ID_1,
} from './helpers'

const DETAILS_PATH = `/api/external-service/tasks/${TASK_ID_1}`

function renderDetails() {
  return render(
    <MemoryRouter initialEntries={[`/external-service/tasks/${TASK_ID_1}`]}>
      <AuthProvider>
        <Routes>
          <Route path="/external-service/tasks/:businessTaskId" element={<ExternalServiceTaskDetailsPage />} />
        </Routes>
      </AuthProvider>
    </MemoryRouter>,
  )
}

beforeEach(() => {
  localStorage.clear()
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe('external-service: внешняя карточка задания', () => {
  it('показывает бизнес-поля, факт исполнения и ссылки на отфильтрованные журналы', async () => {
    const fetchMock = stubFetchRoutes(
      meAuthenticated(OPERATOR),
      externalTaskDetailsRoute(TASK_ID_1, () =>
        jsonResponse(
          externalTaskDetails({
            title: 'Выгрузка реестра контрагентов',
            operationsTotal: 3,
            executionsTotal: 1,
          }),
        ),
      ),
    )

    renderDetails()

    expect(await screen.findByRole('heading', { name: 'Выгрузка реестра контрагентов' })).toBeInTheDocument()
    const facts = screen.getByLabelText('Бизнес-поля задания')
    expect(facts).toHaveTextContent('Ежедневная выгрузка реестра контрагентов во внешнюю систему')
    expect(facts).toHaveTextContent(TASK_ID_1)
    expect(facts).toHaveTextContent('Исполнено успешно')
    expect(facts).toHaveTextContent('Операций по заданию')
    expect(facts).toHaveTextContent('3')

    const execution = screen.getByLabelText('Факт бизнес-исполнения')
    expect(execution).toHaveTextContent('Успешно')
    expect(execution).toHaveTextContent(formatUtcAsLocal('2026-12-08T10:01:00Z'))
    expect(execution).toHaveTextContent('41')

    const links = screen.getByLabelText('Сопоставление с журналами')
    const view = within(links)
    expect(view.getByRole('link', { name: 'Операции задания' })).toHaveAttribute(
      'href',
      `/external-service/operations?businessTaskId=${TASK_ID_1}`,
    )
    expect(view.getByRole('link', { name: 'Исполнения задания' })).toHaveAttribute(
      'href',
      `/external-service/executions?businessTaskId=${TASK_ID_1}`,
    )
    expect(view.getByRole('link', { name: 'Результаты задания' })).toHaveAttribute(
      'href',
      `/external-service/results?businessTaskId=${TASK_ID_1}`,
    )
    expect(view.getByRole('link', { name: 'Внутренняя карточка задания' })).toHaveAttribute(
      'href',
      `/operator/tasks/${TASK_ID_1}`,
    )

    await waitFor(() =>
      expect(
        fetchMock.mock.calls.map((call) => String(call[0])).filter((url) => url === DETAILS_PATH),
      ).toHaveLength(1),
    )
  })

  it('руководителю ссылка ведёт на общую read-only карточку /tasks/{id}', async () => {
    stubFetchRoutes(meAuthenticated(MANAGER), externalTaskDetailsRoute(TASK_ID_1))

    renderDetails()

    const links = await screen.findByLabelText('Сопоставление с журналами')
    expect(within(links).getByRole('link', { name: 'Внутренняя карточка задания' })).toHaveAttribute(
      'href',
      `/tasks/${TASK_ID_1}`,
    )
  })

  it('задание без исполнения показывает это явно, а не выдуманный факт', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      externalTaskDetailsRoute(TASK_ID_1, () =>
        jsonResponse(
          externalTaskDetails({
            status: 'ACCEPTED',
            executionsTotal: 0,
            execution: null,
          }),
        ),
      ),
    )

    renderDetails()

    const execution = await screen.findByLabelText('Факт бизнес-исполнения')
    expect(execution).toHaveTextContent('Бизнес-исполнение ещё не выполнялось')
    expect(execution).not.toHaveTextContent('Запись исполнения')
  })

  it('неизвестное задание (404) показывает ошибку сервера, а не пустую карточку', async () => {
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      externalTaskDetailsRoute(TASK_ID_1, () =>
        jsonResponse(
          {
            timestamp: '2026-12-08T10:00:00Z',
            status: 404,
            code: 'NOT_FOUND',
            message: 'Внешнее задание не найдено',
            path: DETAILS_PATH,
          },
          404,
        ),
      ),
    )

    renderDetails()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Не удалось загрузить данные')
    expect(alert).toHaveTextContent('Внешнее задание не найдено')
    expect(screen.queryByLabelText('Бизнес-поля задания')).not.toBeInTheDocument()
  })

  it('ошибка 502 показывает время последнего успешного чтения и восстанавливается повтором', async () => {
    let attempts = 0
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      externalTaskDetailsRoute(TASK_ID_1, () => {
        attempts += 1
        return attempts === 1
          ? externalReadError('Эмулятор недоступен', '2026-12-08T09:40:00Z', DETAILS_PATH)
          : jsonResponse(externalTaskDetails())
      }),
    )

    renderDetails()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Внешний сервис недоступен')
    expect(alert).toHaveTextContent(`Последнее успешное чтение: ${formatUtcAsLocal('2026-12-08T09:40:00Z')}`)

    fireEvent.click(screen.getByRole('button', { name: 'Повторить загрузку' }))
    expect(await screen.findByLabelText('Бизнес-поля задания')).toBeInTheDocument()
  })

  it('показывает состояние загрузки до ответа сервера', async () => {
    let resolveDetails: ((response: Response) => void) | null = null
    stubFetchRoutes(
      meAuthenticated(OPERATOR),
      externalTaskDetailsRoute(
        TASK_ID_1,
        () =>
          new Promise<Response>((resolve) => {
            resolveDetails = resolve
          }),
      ),
    )

    renderDetails()

    expect(await screen.findByText('Загрузка внешнего задания…')).toBeInTheDocument()
    resolveDetails!(jsonResponse(externalTaskDetails()))
    expect(await screen.findByLabelText('Бизнес-поля задания')).toBeInTheDocument()
  })

  it('карточка не содержит изменяющих действий', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), externalTaskDetailsRoute(TASK_ID_1))

    renderDetails()

    expect(await screen.findByLabelText('Бизнес-поля задания')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /повторить отправку|закрыть|изменить|сохранить/i })).not.toBeInTheDocument()
    const methods = fetchMock.mock.calls.map((call) => (call[1] as RequestInit | undefined)?.method ?? 'GET')
    expect(new Set(methods)).toEqual(new Set(['GET']))
  })
})
