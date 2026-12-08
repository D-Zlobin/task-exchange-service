import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { MemoryRouter, Route, Routes } from 'react-router-dom'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { formatUtcAsLocal } from '../../api/datetime'
import { ExternalServiceStatePage } from '../../pages/ExternalServiceStatePage'
import { meAuthenticated, stubFetchRoutes } from '../auth-helpers'
import { jsonResponse } from '../fetch-mock'
import {
  externalReadError,
  externalRequestUrls,
  externalServiceState,
  externalServerError,
  externalStateRoute,
  OPERATOR,
} from './helpers'

function renderStatePage() {
  return render(
    <MemoryRouter initialEntries={['/external-service']}>
      <Routes>
        <Route path="/external-service" element={<ExternalServiceStatePage />} />
      </Routes>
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

describe('external-service: состояние внешнего сервиса', () => {
  it('показывает активный пресет, независимые счётчики и навигацию по журналам', async () => {
    const fetchMock = stubFetchRoutes(
      externalStateRoute(() =>
        jsonResponse(
          externalServiceState({
            activeScenario: 'MANUAL_RESULT_DELIVERY',
            tasksReceived: 12,
            operationsReceived: 30,
            executionsCompleted: 10,
            resultsPendingDelivery: 2,
          }),
        ),
      ),
    )

    renderStatePage()

    expect(await screen.findByRole('heading', { name: 'Внешний сервис' })).toBeInTheDocument()
    expect(screen.getByText('Ручная доставка результатов')).toBeInTheDocument()
    expect(screen.getByText('MANUAL_RESULT_DELIVERY')).toBeInTheDocument()
    expect(screen.getByText(/Результат сохраняется без callback/)).toBeInTheDocument()

    const counters = screen.getByLabelText('Независимые счётчики')
    expect(counters).toHaveTextContent('12')
    expect(counters).toHaveTextContent('Принято заданий')
    expect(counters).toHaveTextContent('30')
    expect(counters).toHaveTextContent('Получено операций')
    expect(counters).toHaveTextContent('10')
    expect(counters).toHaveTextContent('Фактически исполнено')
    expect(counters).toHaveTextContent('2')
    expect(counters).toHaveTextContent('Ожидает доставки результатов')

    const journals = screen.getByLabelText('Журналы внешнего сервиса')
    expect(journals).toHaveTextContent(/только для чтения/)
    for (const [name, href] of [
      ['Внешние задания', '/external-service/tasks'],
      ['Операции', '/external-service/operations'],
      ['Исполнения', '/external-service/executions'],
      ['Результаты', '/external-service/results'],
      ['Аудит', '/external-service/audit'],
    ] as const) {
      expect(screen.getByRole('link', { name })).toHaveAttribute('href', href)
    }

    await waitFor(() => expect(externalRequestUrls(fetchMock)).toEqual(['/api/external-service/state']))
  })

  it('ошибка 502 показывает сообщение и время последнего успешного чтения, а не нулевые счётчики', async () => {
    stubFetchRoutes(
      externalStateRoute(() => externalReadError('Эмулятор недоступен', '2026-12-08T09:55:00Z')),
    )

    renderStatePage()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Внешний сервис недоступен')
    expect(alert).toHaveTextContent('Эмулятор недоступен')
    expect(alert).toHaveTextContent(`Последнее успешное чтение: ${formatUtcAsLocal('2026-12-08T09:55:00Z')}`)
    expect(alert).toHaveTextContent(/устаревший журнал не выглядел актуальным/)
    expect(screen.queryByLabelText('Независимые счётчики')).not.toBeInTheDocument()
  })

  it('ошибка 502 без успешных чтений (lastSuccessfulReadAt = null) называет это состояние явно', async () => {
    stubFetchRoutes(externalStateRoute(() => externalReadError('Эмулятор недоступен', null)))

    renderStatePage()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Успешных чтений внешнего сервиса ещё не было.')
    expect(alert).not.toHaveTextContent('Последнее успешное чтение:')
  })

  it('повтор после ошибки 502 перечитывает состояние и показывает данные', async () => {
    let attempts = 0
    const fetchMock = stubFetchRoutes(
      externalStateRoute(() => {
        attempts += 1
        return attempts === 1 ? externalReadError() : jsonResponse(externalServiceState())
      }),
    )

    renderStatePage()

    expect(await screen.findByRole('alert')).toHaveTextContent('Внешний сервис недоступен')
    fireEvent.click(screen.getByRole('button', { name: 'Повторить загрузку' }))

    expect(await screen.findByLabelText('Независимые счётчики')).toBeInTheDocument()
    expect(externalRequestUrls(fetchMock)).toHaveLength(2)
  })

  it('прочая серверная ошибка показывается общим блоком без подмены счётчиками', async () => {
    stubFetchRoutes(externalStateRoute(() => externalServerError('Сбой основного backend')))

    renderStatePage()

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Не удалось загрузить данные')
    expect(alert).toHaveTextContent('Сбой основного backend')
    expect(screen.queryByLabelText('Независимые счётчики')).not.toBeInTheDocument()
  })

  it('показывает состояние загрузки до ответа сервера', async () => {
    let resolveState: ((response: Response) => void) | null = null
    stubFetchRoutes(
      externalStateRoute(
        () =>
          new Promise<Response>((resolve) => {
            resolveState = resolve
          }),
      ),
    )

    renderStatePage()

    expect(await screen.findByText('Загрузка состояния внешнего сервиса…')).toBeInTheDocument()
    resolveState!(jsonResponse(externalServiceState()))
    expect(await screen.findByLabelText('Независимые счётчики')).toBeInTheDocument()
  })

  it('не отправляет изменяющих запросов и не показывает управляющих действий владельца', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), externalStateRoute())

    renderStatePage()

    expect(await screen.findByLabelText('Независимые счётчики')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /сменить пресет|доставить|создать результат|release/i })).not.toBeInTheDocument()
    const methods = fetchMock.mock.calls.map((call) => (call[1] as RequestInit | undefined)?.method ?? 'GET')
    expect(new Set(methods)).toEqual(new Set(['GET']))
  })
})
