import { fireEvent, screen, waitFor, within } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import {
  auditEntry,
  consoleDataHandler,
  jsonResponse,
  pageOf,
  renderConsole,
  resultEntry,
  stateBody,
  stubFetch,
  TASK_ID_A,
  taskDetail,
} from '../console-harness'

/**
 * S06-WP06-05-05. Сквозной регресс цепочки «исправленный результат → ручная
 * доставка → внешний аудит» в одном сеансе консоли
 * (docs/spec/04-emulator-contract.md §«Исправленный результат»: новый result_id,
 * прежние результаты и журнал исполнений не изменяются, счётчик исполнений не
 * увеличивается; создание и каждая доставка попадают во внешний аудит с автором
 * и временем — П12.6, П16.7): создание исправленного результата с новым ключом,
 * его ручная доставка отдельной командой со своим ключом, затем страница аудита
 * показывает обе команды с автором-владельцем и временем.
 */

const RESULT_OLD = '10000000-0000-4000-8000-00000000000a'
const CREATED_ID = '10000000-0000-4000-8000-0000000000c1'
const CREATE_URL = `/management/api/tasks/${TASK_ID_A}/results`

function createdView() {
  return {
    resultId: CREATED_ID,
    businessTaskId: TASK_ID_A,
    outcome: 'SUCCESS',
    source: 'CORRECTED',
    occurredAt: '2026-12-08T09:00:00Z',
    sequence: 42,
  }
}

function chainHandler() {
  let resultsReads = 0
  const base = consoleDataHandler({
    state: stateBody({ activeScenario: 'MANUAL_RESULT_DELIVERY' }),
    taskDetail: taskDetail(TASK_ID_A),
    audit: pageOf([
      auditEntry(2, {
        action: 'CORRECTED_RESULT_CREATED',
        scenario: null,
        resultIds: [CREATED_ID],
        occurredAt: '2026-12-08T10:19:00Z',
      }),
      auditEntry(1, {
        action: 'RESULTS_RELEASED',
        scenario: null,
        resultIds: [CREATED_ID],
        occurredAt: '2026-12-08T10:20:00Z',
      }),
    ]),
  })
  return async (url: string, init?: RequestInit): Promise<Response> => {
    if (init?.method === 'POST' && url === CREATE_URL) {
      return jsonResponse(createdView(), 201)
    }
    if (url === '/management/api/results/release') {
      const body = JSON.parse(String(init?.body)) as { resultIds: string[] }
      return jsonResponse({
        deliveries: body.resultIds.map((resultId, index) => ({
          resultId,
          deliveredAt: `2026-12-08T10:20:0${index + 1}Z`,
        })),
      })
    }
    if (url.startsWith('/management/api/results?')) {
      resultsReads += 1
      if (resultsReads === 1) {
        return jsonResponse(pageOf([resultEntry(1, RESULT_OLD)]))
      }
      return jsonResponse(
        pageOf([
          resultEntry(42, CREATED_ID, {
            source: 'CORRECTED',
            occurredAt: '2026-12-08T09:00:00Z',
            delivery:
              resultsReads >= 3
                ? { status: 'DELIVERED', attempts: 1, lastAttemptAt: '2026-12-08T10:20:00Z', deliveredAt: '2026-12-08T10:20:01Z' }
                : { status: 'PENDING', attempts: 0, lastAttemptAt: null, deliveredAt: null },
          }),
          resultEntry(1, RESULT_OLD),
        ]),
      )
    }
    return base(url)
  }
}

describe('S06-WP06-05-05: цепочка исправленного результата до внешнего аудита (контракт §исправленный результат, П12.6, П16.7)', () => {
  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('создание с новым ключом → ручная доставка отдельной командой → аудит фиксирует обе команды владельца с временем', async () => {
    let keyIndex = 0
    const keys = ['create-key-1', 'release-key-1']
    vi.stubGlobal('crypto', { randomUUID: () => keys[keyIndex++] ?? `unexpected-key-${keyIndex}` })
    const calls = stubFetch(chainHandler())
    renderConsole(`/results?businessTaskId=${TASK_ID_A}`)

    // Шаг 1. Создание исправленного результата: новая запись с новым resultId
    await screen.findByText(RESULT_OLD)
    fireEvent.change(await screen.findByLabelText(/Payload успешного результата/), {
      target: { value: '{"status":"исправлено"}' },
    })
    fireEvent.change(screen.getByLabelText(/Время наступления исхода occurredAt/), {
      target: { value: '2026-12-08T09:00' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Создать исправленный результат' }))

    const success = await screen.findByText(/Исправленный результат создан новой записью/)
    const successBlock = success.closest('.state-block') as HTMLElement
    expect(successBlock).toHaveTextContent(CREATED_ID)
    expect(successBlock).toHaveTextContent('Прежние записи журнала результатов и журнал исполнений не изменены')
    expect(successBlock).toHaveTextContent('фактических исполнений по заданию по-прежнему 1')

    // журнал перечитан: новый resultId появился, прежняя запись на месте без изменений
    await waitFor(() => expect(screen.getAllByText(CREATED_ID).length).toBeGreaterThanOrEqual(2))
    expect(screen.getByText('Исправленный владельцем', { selector: 'td .badge' })).toBeInTheDocument()
    expect(screen.getByText(RESULT_OLD)).toBeInTheDocument()

    const createCall = calls.find(
      (call) => call.init?.method === 'POST' && call.url === CREATE_URL,
    )
    expect(createCall).toBeDefined()
    expect((createCall?.init?.headers as Record<string, string>)['Idempotency-Key']).toBe('create-key-1')

    // Шаг 2. Ручная доставка созданного результата — отдельная намеренная команда
    fireEvent.click(screen.getByRole('button', { name: 'Добавить resultId в очередь ручной доставки' }))
    fireEvent.click(screen.getByRole('button', { name: 'Подготовить команду доставки (1)' }))
    fireEvent.click(screen.getByRole('button', { name: 'Подтвердить доставку' }))
    expect(await screen.findByText(/Доставлено результатов: 1/)).toBeInTheDocument()

    const releaseCall = calls.find(
      (call) => call.init?.method === 'POST' && call.url === '/management/api/results/release',
    )
    expect(releaseCall).toBeDefined()
    // создание и доставка — разные команды с разными ключами идемпотентности
    expect((releaseCall?.init?.headers as Record<string, string>)['Idempotency-Key']).toBe('release-key-1')
    expect(JSON.parse(String(releaseCall?.init?.body))).toEqual({ resultIds: [CREATED_ID] })

    // журнал результатов обновлён: запись доставлена, прежняя не изменена
    await waitFor(() =>
      expect(screen.getAllByText('Доставлен', { selector: 'td .badge' })).toHaveLength(1),
    )
    expect(screen.getByText(RESULT_OLD)).toBeInTheDocument()

    // Шаг 3. Внешний аудит: обе команды владельца зафиксированы с автором и временем
    fireEvent.click(screen.getByRole('link', { name: 'Аудит' }))
    expect(await screen.findByRole('heading', { name: 'Внешний аудит действий' })).toBeInTheDocument()

    const createdRow = screen.getAllByRole('row').find((row) => row.textContent?.includes('Создан исправленный результат'))
    expect(createdRow).toBeDefined()
    expect(within(createdRow as HTMLElement).getByText('Владелец')).toBeInTheDocument()
    expect(within(createdRow as HTMLElement).getByText('owner')).toBeInTheDocument()
    expect(within(createdRow as HTMLElement).getByText('2026-12-08 10:19:00 UTC')).toBeInTheDocument()
    expect(within(createdRow as HTMLElement).getAllByRole('link', { name: CREATED_ID })).toHaveLength(1)

    const releasedRow = screen.getAllByRole('row').find((row) => row.textContent?.includes('Ручная доставка результатов'))
    expect(releasedRow).toBeDefined()
    expect(within(releasedRow as HTMLElement).getByText('Владелец')).toBeInTheDocument()
    expect(within(releasedRow as HTMLElement).getByText('2026-12-08 10:20:00 UTC')).toBeInTheDocument()
    expect(within(releasedRow as HTMLElement).getByRole('link', { name: CREATED_ID })).toBeInTheDocument()

    // аудит прочитан только чтением
    for (const call of calls.filter((item) => item.url.startsWith('/management/api/audit'))) {
      expect(call.init?.method ?? 'GET').toBe('GET')
    }
  })
})
