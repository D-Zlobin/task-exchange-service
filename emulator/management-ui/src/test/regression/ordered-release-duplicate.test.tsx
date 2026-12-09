import { fireEvent, screen, within } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import {
  jsonResponse,
  pageOf,
  renderConsole,
  resultEntry,
  stubFetch,
} from '../console-harness'

/**
 * S06-WP06-05-06. Регресс упорядоченной ручной доставки с намеренным повтором
 * одного result_id в одной команде (docs/spec/04-emulator-contract.md
 * §«Независимая консоль владельца»: POST /management/api/results/release
 * доставляет выбранные result_id «в указанном порядке»; «повтор одного
 * result_id в намеренно разных командах доставки разрешён и воспроизводит
 * дубль» — П12.2): очередь [B, A, B] уходит в теле одной команды в точном
 * порядке выбора, дубль помечен в диалоге подтверждения, порядок команды
 * показан до отправки.
 */

const RESULT_A = '10000000-0000-4000-8000-00000000000a'
const RESULT_B = '10000000-0000-4000-8000-00000000000b'

function duplicateHandler() {
  return async (url: string, init?: RequestInit): Promise<Response> => {
    if (url === '/management/api/me') {
      return jsonResponse({ login: 'owner' })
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
    if (url.startsWith('/management/api/results')) {
      return jsonResponse(pageOf([resultEntry(2, RESULT_A), resultEntry(1, RESULT_B)]))
    }
    return new Response(JSON.stringify({ message: 'not found' }), { status: 404 })
  }
}

describe('S06-WP06-05-06: упорядоченный release с повтором result_id (контракт §консоль владельца, П12.2)', () => {
  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('команда [B, A, B] сохраняет точный порядок очереди, включая намеренный дубль, и уходит одним запросом с новым ключом', async () => {
    vi.stubGlobal('crypto', { randomUUID: () => 'release-key-duplicate' })
    const calls = stubFetch(duplicateHandler())
    renderConsole('/results')

    // Очередь формируется в порядке отметок: B, затем A, затем намеренный повтор B
    fireEvent.click(await screen.findByRole('checkbox', { name: `Выбрать результат ${RESULT_B} к ручной доставке` }))
    fireEvent.click(screen.getByRole('checkbox', { name: `Выбрать результат ${RESULT_A} к ручной доставке` }))
    fireEvent.click(screen.getByRole('button', { name: `Повторить ID ${RESULT_B} в очереди доставки` }))

    const queue = within(screen.getByRole('list', { name: 'Очередь ручной доставки' })).getAllByRole('listitem')
    expect(queue).toHaveLength(3)
    expect(queue[0]).toHaveTextContent(RESULT_B)
    expect(queue[1]).toHaveTextContent(RESULT_A)
    expect(queue[2]).toHaveTextContent(RESULT_B)
    expect(queue[2]).toHaveTextContent('дубль в этой команде')

    // Подтверждение показывает порядок команды до отправки
    fireEvent.click(screen.getByRole('button', { name: 'Подготовить команду доставки (3)' }))
    const dialog = screen.getByRole('alertdialog', { name: 'Подтверждение ручной доставки результатов' })
    const dialogItems = within(within(dialog).getByRole('list', { name: 'Порядок доставки команды' })).getAllByRole('listitem')
    expect(dialogItems.map((item) => item.textContent)).toEqual([
      expect.stringContaining(RESULT_B),
      expect.stringContaining(RESULT_A),
      expect.stringContaining(RESULT_B),
    ])

    fireEvent.click(within(dialog).getByRole('button', { name: 'Подтвердить доставку' }))

    // Тело одной команды воспроизводит порядок и намеренный дубль
    const releaseCalls = calls.filter(
      (call) => call.init?.method === 'POST' && call.url === '/management/api/results/release',
    )
    expect(releaseCalls).toHaveLength(1)
    expect(JSON.parse(String(releaseCalls[0].init?.body))).toEqual({ resultIds: [RESULT_B, RESULT_A, RESULT_B] })
    expect((releaseCalls[0].init?.headers as Record<string, string>)['Idempotency-Key']).toBe('release-key-duplicate')
    expect(await screen.findByText(/Доставлено результатов: 3/)).toBeInTheDocument()
  })
})
