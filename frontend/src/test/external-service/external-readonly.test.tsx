import { screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { meAuthenticated, stubFetchRoutes, type StubRole } from '../auth-helpers'
import { renderAppAt } from '../render-app'
import {
  externalAuditRoute,
  externalExecutionsRoute,
  externalMutationRequests,
  externalOperationsRoute,
  externalRequestUrls,
  externalResultsRoute,
  externalStateRoute,
  externalTaskDetailsRoute,
  externalTaskListRoute,
  MANAGER,
  OPERATOR,
  TASK_ID_1,
} from './helpers'

const OWNER_CONTROL_PATTERN =
  /сменить пресет|выбрать пресет|доставить|создать исправленный|создать результат|release|изменить журнал/i

function stubAllExternalRoutes() {
  return [
    externalStateRoute(),
    externalTaskListRoute(),
    externalTaskDetailsRoute(TASK_ID_1),
    externalOperationsRoute(),
    externalExecutionsRoute(),
    externalResultsRoute(),
    externalAuditRoute(),
  ]
}

function expectOnlyReadOnlyRequests(fetchMock: ReturnType<typeof vi.fn>) {
  // Ни одного изменяющего запроса к прокси внешнего сервиса.
  expect(externalMutationRequests(fetchMock)).toEqual([])
  // Все обращения к прокси — GET без Idempotency-Key (изменяющих команд нет).
  const externalCalls = fetchMock.mock.calls.filter((call) =>
    String(call[0]).startsWith('/api/external-service'),
  )
  for (const call of externalCalls) {
    const init = call[1] as RequestInit | undefined
    expect(init?.method ?? 'GET').toBe('GET')
    const headers = (init?.headers ?? {}) as Record<string, string>
    expect(headers['Idempotency-Key']).toBeUndefined()
  }
}

/**
 * Статические заголовки страниц появляются раньше данных: проверка запросов
 * ждёт фактического обращения к прокси, иначе под нагрузкой возможна гонка.
 */
async function waitForExternalReads(fetchMock: ReturnType<typeof vi.fn>) {
  await waitFor(() => expect(externalRequestUrls(fetchMock).length).toBeGreaterThan(0))
}

function expectNoOwnerControls() {
  expect(screen.queryByRole('button', { name: OWNER_CONTROL_PATTERN })).not.toBeInTheDocument()
  expect(screen.queryByRole('link', { name: OWNER_CONTROL_PATTERN })).not.toBeInTheDocument()
  expect(screen.queryByRole('textbox', { name: OWNER_CONTROL_PATTERN })).not.toBeInTheDocument()
}

beforeEach(() => {
  localStorage.clear()
})

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe('external-service: read-only контур без управляющих действий', () => {
  it.each([
    ['/external-service', 'Внешний сервис'],
    ['/external-service/tasks', 'Внешние задания'],
    [`/external-service/tasks/${TASK_ID_1}`, 'Выгрузка реестра контрагентов'],
    ['/external-service/operations', 'Внешние операции'],
    ['/external-service/executions', 'Внешние исполнения'],
    ['/external-service/results', 'Внешние результаты'],
    ['/external-service/audit', 'Внешний аудит'],
  ] as const)('оператор: %s только читает и не содержит действий владельца', async (path, heading) => {
    const fetchMock = stubFetchRoutes(meAuthenticated(OPERATOR), ...stubAllExternalRoutes())

    renderAppAt(path)

    expect(await screen.findByRole('heading', { name: heading })).toBeInTheDocument()
    await waitForExternalReads(fetchMock)
    expectOnlyReadOnlyRequests(fetchMock)
    expectNoOwnerControls()
  })

  it.each([
    ['/external-service', 'Внешний сервис'],
    ['/external-service/tasks', 'Внешние задания'],
    [`/external-service/tasks/${TASK_ID_1}`, 'Выгрузка реестра контрагентов'],
    ['/external-service/operations', 'Внешние операции'],
    ['/external-service/executions', 'Внешние исполнения'],
    ['/external-service/results', 'Внешние результаты'],
    ['/external-service/audit', 'Внешний аудит'],
  ] as const)('руководитель: %s только читает и не содержит действий владельца', async (path, heading) => {
    const fetchMock = stubFetchRoutes(meAuthenticated(MANAGER), ...stubAllExternalRoutes())

    renderAppAt(path)

    expect(await screen.findByRole('heading', { name: heading })).toBeInTheDocument()
    await waitForExternalReads(fetchMock)
    expectOnlyReadOnlyRequests(fetchMock)
    expectNoOwnerControls()
  })

  it.each(['OPERATOR', 'MANAGER'] as StubRole[])(
    '%s: идентификаторы операций и результатов доступны для сопоставления с внутренней историей',
    async (role) => {
      const user = role === 'OPERATOR' ? OPERATOR : MANAGER
      stubFetchRoutes(
        meAuthenticated(user),
        externalOperationsRoute(),
        externalResultsRoute(),
        externalAuditRoute(),
      )

      const operations = renderAppAt('/external-service/operations')
      expect(await screen.findByText(/operation_id:/)).toBeInTheDocument()
      operations.unmount()

      const results = renderAppAt('/external-service/results')
      expect(await screen.findByText(/result_id:/)).toBeInTheDocument()
      results.unmount()

      renderAppAt('/external-service/audit')
      expect(await screen.findByText(/Запись аудита:/)).toBeInTheDocument()
    },
  )
})
