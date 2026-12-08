import { fireEvent, screen, waitFor, within } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import {
  apiErrorResponse,
  jsonResponse,
  pageOf,
  renderConsole,
  requestedUrls,
  resultEntry,
  stubFetch,
  TASK_ID_A,
  TASK_ID_B,
} from '../console-harness'

const RESULT_A = '10000000-0000-4000-8000-00000000000a'
const RESULT_B = '10000000-0000-4000-8000-00000000000b'
const RESULT_C = '10000000-0000-4000-8000-00000000000c'

const DELIVERED_DELIVERY = {
  status: 'DELIVERED',
  attempts: 2,
  lastAttemptAt: '2026-12-08T10:17:00Z',
  deliveredAt: '2026-12-08T10:17:05Z',
}

function releaseHandler(
  options: {
    results?: unknown | ((url: string) => unknown)
    onRelease?: (init?: RequestInit) => Promise<Response>
  } = {},
) {
  return async (url: string, init?: RequestInit): Promise<Response> => {
    if (url === '/management/api/me') {
      return jsonResponse({ login: 'owner' })
    }
    if (url.startsWith('/management/api/results/release')) {
      if (init?.method !== 'POST') {
        return apiErrorResponse(405, 'METHOD_NOT_ALLOWED', 'Ожидался POST', url)
      }
      return options.onRelease
        ? options.onRelease(init)
        : jsonResponse({ deliveries: [] })
    }
    if (url.startsWith('/management/api/results')) {
      const body =
        typeof options.results === 'function' ? options.results(url) : options.results
      return jsonResponse(body ?? pageOf([], { size: 10 }))
    }
    return apiErrorResponse(404, 'NOT_FOUND', `Неизвестный путь консоли: ${url}`, url)
  }
}

function stubReleaseKeys(keys: string[]) {
  let index = 0
  vi.stubGlobal('crypto', {
    randomUUID: () => keys[index++] ?? `unexpected-key-${index}`,
  })
}

function releaseCalls(calls: { url: string; init?: RequestInit }[]): { url: string; init?: RequestInit }[] {
  return calls.filter((call) => call.url === '/management/api/results/release')
}

function resultListCalls(calls: { url: string }[]): string[] {
  return requestedUrls(calls).filter((url) => url.startsWith('/management/api/results?'))
}

function checkboxOf(resultId: string): HTMLElement {
  return screen.getByRole('checkbox', {
    name: `Выбрать результат ${resultId} к ручной доставке`,
  })
}

function queueItems(): HTMLElement[] {
  return within(screen.getByRole('list', { name: 'Очередь ручной доставки' })).getAllByRole('listitem')
}

function rowOf(resultId: string): HTMLElement {
  const row = screen.getAllByRole('row').find((item) => item.textContent?.includes(resultId))
  if (!row) throw new Error(`Строка результата ${resultId} не найдена`)
  return row
}

function deliveredBodyFor(resultIds: string[]) {
  return {
    deliveries: resultIds.map((resultId, index) => ({
      resultId,
      deliveredAt: `2026-12-08T10:20:0${index + 1}Z`,
    })),
  }
}

describe('ручная доставка результатов в консоли владельца (WP-03-08)', () => {
  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('показывает журнал результатов со статусами доставки и попытками; записи журнала не редактируются, создание — отдельная команда WP-04-13', async () => {
    stubFetch(
      releaseHandler({
        results: pageOf([
          resultEntry(2, RESULT_A, { businessTaskId: TASK_ID_A }),
          resultEntry(1, RESULT_B, {
            businessTaskId: TASK_ID_B,
            outcome: 'FAILURE',
            source: 'CORRECTED',
            operationId: null,
            delivery: DELIVERED_DELIVERY,
          }),
        ]),
      }),
    )
    renderConsole('/results')

    expect(await screen.findByRole('heading', { name: 'Журнал результатов и доставок' })).toBeInTheDocument()
    const table = await screen.findByRole('table')
    expect(within(table).getByText('Ожидает доставки')).toBeInTheDocument()
    expect(within(table).getByText('Доставлен', { selector: 'td .badge' })).toBeInTheDocument()
    expect(within(table).getByText('Успешный исход')).toBeInTheDocument()
    expect(within(table).getByText('Ошибка исполнения')).toBeInTheDocument()
    expect(within(table).getByText('Исправленный владельцем')).toBeInTheDocument()
    // число попыток доставленного результата
    expect(within(rowOf(RESULT_B)).getByText('2')).toBeInTheDocument()

    // журнал остаётся read-only: ни в таблице, ни в строках нет средств редактирования записей
    expect(screen.getAllByText(/не редактируется/).length).toBeGreaterThanOrEqual(2)
    expect(within(table).queryByRole('textbox')).not.toBeInTheDocument()
    expect(
      within(table).queryByRole('button', { name: /редактировать|изменить/i }),
    ).not.toBeInTheDocument()
    // создание исправленного результата существует только как отдельная явная команда (WP-04-13)
    expect(screen.getByRole('heading', { name: 'Создать исправленный результат' })).toBeInTheDocument()
  })

  it('сбой чтения журнала показывает ошибку без подмены пустым журналом; повтор восстанавливает список', async () => {
    let resultsAttempts = 0
    stubFetch(
      releaseHandler({
        results: () => {
          resultsAttempts += 1
          if (resultsAttempts === 1) {
            throw new TypeError('fetch failed')
          }
          return pageOf([resultEntry(1, RESULT_A)])
        },
      }),
    )
    renderConsole('/results')

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('Сетевой сбой')

    fireEvent.click(screen.getByRole('button', { name: 'Повторить' }))

    expect(await screen.findByText('Ожидает доставки', { selector: 'td .badge' })).toBeInTheDocument()
    expect(resultsAttempts).toBe(2)
  })

  it('выбор доступен только ожидающим (PENDING) результатам', async () => {
    stubFetch(
      releaseHandler({
        results: pageOf([
          resultEntry(2, RESULT_A),
          resultEntry(1, RESULT_B, { delivery: DELIVERED_DELIVERY }),
        ]),
      }),
    )
    renderConsole('/results')

    const pending = await screen.findByRole('checkbox', {
      name: `Выбрать результат ${RESULT_A} к ручной доставке`,
    })
    expect(pending).toBeEnabled()
    expect(
      screen.queryByRole('checkbox', { name: `Выбрать результат ${RESULT_B} к ручной доставке` }),
    ).not.toBeInTheDocument()
    expect(screen.getAllByRole('checkbox')).toHaveLength(1)
  })

  it('выбор формирует очередь в порядке отметок, а не в порядке таблицы', async () => {
    stubFetch(
      releaseHandler({
        results: pageOf([resultEntry(2, RESULT_A), resultEntry(1, RESULT_B)]),
      }),
    )
    renderConsole('/results')

    fireEvent.click(await screen.findByRole('checkbox', { name: `Выбрать результат ${RESULT_B} к ручной доставке` }))
    fireEvent.click(checkboxOf(RESULT_A))

    const items = queueItems()
    expect(items).toHaveLength(2)
    expect(items[0]).toHaveTextContent(RESULT_B)
    expect(items[1]).toHaveTextContent(RESULT_A)

    fireEvent.click(checkboxOf(RESULT_B))
    const remaining = queueItems()
    expect(remaining).toHaveLength(1)
    expect(remaining[0]).toHaveTextContent(RESULT_A)
  })

  it('повтор ID добавляет дубль в очередь и помечает его как дубль команды', async () => {
    stubFetch(releaseHandler({ results: pageOf([resultEntry(1, RESULT_A)]) }))
    renderConsole('/results')

    fireEvent.click(await screen.findByRole('checkbox', { name: `Выбрать результат ${RESULT_A} к ручной доставке` }))
    fireEvent.click(
      screen.getByRole('button', { name: `Повторить ID ${RESULT_A} в очереди доставки` }),
    )

    const items = queueItems()
    expect(items).toHaveLength(2)
    expect(items[0]).toHaveTextContent(RESULT_A)
    expect(items[1]).toHaveTextContent(RESULT_A)
    expect(items[1]).toHaveTextContent('дубль в этой команде')
  })

  it('изменение порядка кнопками Выше/Ниже меняет позиции доставки', async () => {
    stubFetch(
      releaseHandler({
        results: pageOf([resultEntry(3, RESULT_A), resultEntry(2, RESULT_B), resultEntry(1, RESULT_C)]),
      }),
    )
    renderConsole('/results')

    fireEvent.click(await screen.findByRole('checkbox', { name: `Выбрать результат ${RESULT_A} к ручной доставке` }))
    fireEvent.click(checkboxOf(RESULT_B))
    fireEvent.click(checkboxOf(RESULT_C))
    expect(queueItems().map((item) => item.textContent)).toEqual([
      expect.stringContaining(RESULT_A),
      expect.stringContaining(RESULT_B),
      expect.stringContaining(RESULT_C),
    ])

    fireEvent.click(screen.getByRole('button', { name: 'Переместить выше позицию 3' }))
    fireEvent.click(screen.getByRole('button', { name: 'Переместить ниже позицию 1' }))
    expect(queueItems().map((item) => item.textContent)).toEqual([
      expect.stringContaining(RESULT_C),
      expect.stringContaining(RESULT_A),
      expect.stringContaining(RESULT_B),
    ])
  })

  it('подтверждённая команда отправляет упорядоченный список с новым случайным Idempotency-Key и перечитывает журнал', async () => {
    stubReleaseKeys(['release-key-1'])
    let resultsGets = 0
    const calls = stubFetch(
      releaseHandler({
        results: () => {
          resultsGets += 1
          if (resultsGets === 1) {
            return pageOf([resultEntry(2, RESULT_A), resultEntry(1, RESULT_B)])
          }
          return pageOf([
            resultEntry(2, RESULT_A, {
              delivery: {
                status: 'DELIVERED',
                attempts: 1,
                lastAttemptAt: '2026-12-08T10:20:00Z',
                deliveredAt: '2026-12-08T10:20:01Z',
              },
            }),
            resultEntry(1, RESULT_B, {
              delivery: {
                status: 'DELIVERED',
                attempts: 1,
                lastAttemptAt: '2026-12-08T10:20:00Z',
                deliveredAt: '2026-12-08T10:20:02Z',
              },
            }),
          ])
        },
        onRelease: async () => jsonResponse(deliveredBodyFor([RESULT_B, RESULT_A])),
      }),
    )
    renderConsole('/results')

    fireEvent.click(await screen.findByRole('checkbox', { name: `Выбрать результат ${RESULT_B} к ручной доставке` }))
    fireEvent.click(checkboxOf(RESULT_A))
    fireEvent.click(screen.getByRole('button', { name: 'Подготовить команду доставки (2)' }))

    const dialog = screen.getByRole('alertdialog', { name: 'Подтверждение ручной доставки результатов' })
    const dialogOrder = within(dialog).getByRole('list', { name: 'Порядок доставки команды' })
    const dialogItems = within(dialogOrder).getAllByRole('listitem')
    expect(dialogItems[0]).toHaveTextContent(RESULT_B)
    expect(dialogItems[1]).toHaveTextContent(RESULT_A)

    fireEvent.click(within(dialog).getByRole('button', { name: 'Подтвердить доставку' }))

    expect(await screen.findByText(/Доставлено результатов: 2/)).toBeInTheDocument()
    expect(screen.getByText(/доставлен 2026-12-08 10:20:02 UTC/)).toBeInTheDocument()
    expect(screen.getByText(/намеренно новая команда\s+с новым Idempotency-Key/)).toBeInTheDocument()

    const releases = releaseCalls(calls)
    expect(releases).toHaveLength(1)
    expect((releases[0].init?.headers as Record<string, string>)['Idempotency-Key']).toBe('release-key-1')
    expect(JSON.parse(String(releases[0].init?.body))).toEqual({ resultIds: [RESULT_B, RESULT_A] })

    expect(resultsGets).toBe(2)
    expect(await screen.findAllByText('Доставлен', { selector: 'td .badge' })).toHaveLength(2)
    // журнал обновлён: у обеих записей по одной попытке доставки
    expect(within(rowOf(RESULT_A)).getByText('1')).toBeInTheDocument()
    // у RESULT_B последовательность 1 и одна попытка — две ячейки со значением 1
    expect(within(rowOf(RESULT_B)).getAllByText('1')).toHaveLength(2)
    // очередь сохранена после подтверждения
    expect(queueItems()).toHaveLength(2)
  })

  it('двойной клик по подтверждению отправляет ровно один POST', async () => {
    stubReleaseKeys(['release-key-1'])
    let resolveRelease: (response: Response) => void = () => {}
    const calls = stubFetch(
      releaseHandler({
        results: pageOf([resultEntry(1, RESULT_A)]),
        onRelease: () =>
          new Promise<Response>((resolve) => {
            resolveRelease = resolve
          }),
      }),
    )
    renderConsole('/results')

    fireEvent.click(await screen.findByRole('checkbox', { name: `Выбрать результат ${RESULT_A} к ручной доставке` }))
    fireEvent.click(screen.getByRole('button', { name: 'Подготовить команду доставки (1)' }))
    const confirm = screen.getByRole('button', { name: 'Подтвердить доставку' })
    fireEvent.click(confirm)
    fireEvent.click(confirm)

    expect(releaseCalls(calls)).toHaveLength(1)
    expect(screen.getByText(/Доставка результатов…/)).toBeInTheDocument()

    resolveRelease(jsonResponse(deliveredBodyFor([RESULT_A])))
    expect(await screen.findByText(/Доставлено результатов: 1/)).toBeInTheDocument()
    expect(releaseCalls(calls)).toHaveLength(1)
  })

  it('422 отклоняет команду целиком: выбор сохранён, повтор той же команды использует прежний ключ', async () => {
    stubReleaseKeys(['release-key-1'])
    let releaseAttempts = 0
    const calls = stubFetch(
      releaseHandler({
        results: pageOf([resultEntry(1, RESULT_A)]),
        onRelease: async () => {
          releaseAttempts += 1
          if (releaseAttempts === 1) {
            return apiErrorResponse(
              422,
              'RESULTS_NOT_DELIVERABLE',
              'Хотя бы один resultId неизвестен или не подлежит доставке',
              '/management/api/results/release',
            )
          }
          return jsonResponse(deliveredBodyFor([RESULT_A]))
        },
      }),
    )
    renderConsole('/results')

    fireEvent.click(await screen.findByRole('checkbox', { name: `Выбрать результат ${RESULT_A} к ручной доставке` }))
    fireEvent.click(screen.getByRole('button', { name: 'Подготовить команду доставки (1)' }))
    fireEvent.click(screen.getByRole('button', { name: 'Подтвердить доставку' }))

    const alert = await screen.findByRole('alert')
    expect(alert).toHaveTextContent('RESULTS_NOT_DELIVERABLE')
    expect(alert).toHaveTextContent('HTTP 422')
    expect(alert).toHaveTextContent('Очередь и выбор сохранены')
    expect(alert).toHaveTextContent('прежний Idempotency-Key')
    expect(checkboxOf(RESULT_A)).toBeChecked()
    expect(queueItems()).toHaveLength(1)

    fireEvent.click(screen.getByRole('button', { name: 'Подтвердить доставку' }))

    expect(await screen.findByText(/Доставлено результатов: 1/)).toBeInTheDocument()
    const releases = releaseCalls(calls)
    expect(releases).toHaveLength(2)
    for (const call of releases) {
      expect((call.init?.headers as Record<string, string>)['Idempotency-Key']).toBe('release-key-1')
    }
  })

  it('изменение очереди после ошибки создаёт новую команду с новым ключом', async () => {
    stubReleaseKeys(['release-key-1', 'release-key-2'])
    let releaseAttempts = 0
    const calls = stubFetch(
      releaseHandler({
        results: pageOf([resultEntry(2, RESULT_A), resultEntry(1, RESULT_B)]),
        onRelease: async () => {
          releaseAttempts += 1
          if (releaseAttempts === 1) {
            return apiErrorResponse(
              422,
              'RESULTS_NOT_DELIVERABLE',
              'Хотя бы один resultId неизвестен или не подлежит доставке',
              '/management/api/results/release',
            )
          }
          return jsonResponse(deliveredBodyFor([RESULT_A, RESULT_B]))
        },
      }),
    )
    renderConsole('/results')

    fireEvent.click(await screen.findByRole('checkbox', { name: `Выбрать результат ${RESULT_A} к ручной доставке` }))
    fireEvent.click(screen.getByRole('button', { name: 'Подготовить команду доставки (1)' }))
    fireEvent.click(screen.getByRole('button', { name: 'Подтвердить доставку' }))
    await screen.findByRole('alert')

    fireEvent.click(checkboxOf(RESULT_B))
    fireEvent.click(screen.getByRole('button', { name: 'Подтвердить доставку' }))

    expect(await screen.findByText(/Доставлено результатов: 2/)).toBeInTheDocument()
    const releases = releaseCalls(calls)
    expect(releases).toHaveLength(2)
    expect((releases[0].init?.headers as Record<string, string>)['Idempotency-Key']).toBe('release-key-1')
    expect((releases[1].init?.headers as Record<string, string>)['Idempotency-Key']).toBe('release-key-2')
    expect(JSON.parse(String(releases[1].init?.body))).toEqual({ resultIds: [RESULT_A, RESULT_B] })
  })

  it('после окончательного подтверждения повторная отправка — новая команда с новым ключом', async () => {
    stubReleaseKeys(['release-key-1', 'release-key-2'])
    const calls = stubFetch(
      releaseHandler({
        results: pageOf([resultEntry(1, RESULT_A)]),
        onRelease: async (init) => {
          const body = JSON.parse(String(init?.body)) as { resultIds: string[] }
          return jsonResponse(deliveredBodyFor(body.resultIds))
        },
      }),
    )
    renderConsole('/results')

    fireEvent.click(await screen.findByRole('checkbox', { name: `Выбрать результат ${RESULT_A} к ручной доставке` }))
    fireEvent.click(screen.getByRole('button', { name: 'Подготовить команду доставки (1)' }))
    fireEvent.click(screen.getByRole('button', { name: 'Подтвердить доставку' }))
    expect(await screen.findByText(/Доставлено результатов: 1/)).toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Подготовить команду доставки (1)' }))
    fireEvent.click(screen.getByRole('button', { name: 'Подтвердить доставку' }))
    expect(await screen.findByText(/Доставлено результатов: 1/)).toBeInTheDocument()

    const releases = releaseCalls(calls)
    expect(releases).toHaveLength(2)
    expect((releases[0].init?.headers as Record<string, string>)['Idempotency-Key']).toBe('release-key-1')
    expect((releases[1].init?.headers as Record<string, string>)['Idempotency-Key']).toBe('release-key-2')
    expect(JSON.parse(String(releases[1].init?.body))).toEqual({ resultIds: [RESULT_A] })
  })

  it('размонтирование страницы отменяет незавершённую отправку', async () => {
    let resolveRelease: (response: Response) => void = () => {}
    let releaseInit: RequestInit | undefined
    stubFetch(
      releaseHandler({
        results: pageOf([resultEntry(1, RESULT_A)]),
        onRelease: (init) => {
          releaseInit = init
          return new Promise<Response>((resolve) => {
            resolveRelease = resolve
          })
        },
      }),
    )
    const view = renderConsole('/results')

    fireEvent.click(await screen.findByRole('checkbox', { name: `Выбрать результат ${RESULT_A} к ручной доставке` }))
    fireEvent.click(screen.getByRole('button', { name: 'Подготовить команду доставки (1)' }))
    fireEvent.click(screen.getByRole('button', { name: 'Подтвердить доставку' }))
    await waitFor(() => expect(releaseInit).toBeDefined())

    view.unmount()
    expect((releaseInit?.signal as AbortSignal | null | undefined)?.aborted).toBe(true)

    resolveRelease(jsonResponse(deliveredBodyFor([RESULT_A])))
    await new Promise((resolve) => setTimeout(resolve, 0))
  })

  it('фильтр по статусу доставки уходит в GET /management/api/results с сортировкой контракта', async () => {
    const calls = stubFetch(
      releaseHandler({ results: pageOf([resultEntry(1, RESULT_A)]) }),
    )
    renderConsole('/results')

    await screen.findByText('Ожидает доставки', { selector: 'td .badge' })
    const initial = resultListCalls(calls)[0]
    expect(initial).toContain('sort=sequence%2Cdesc')
    expect(initial).toContain('size=10')

    fireEvent.change(screen.getByRole('combobox', { name: 'Статус доставки' }), {
      target: { value: 'PENDING' },
    })

    await waitFor(() => {
      const urls = resultListCalls(calls)
      expect(urls[urls.length - 1]).toContain('deliveryStatus=PENDING')
    })
  })
})
