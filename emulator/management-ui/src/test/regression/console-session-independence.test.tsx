import { fireEvent, screen } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import {
  auditEntry,
  consoleDataHandler,
  executionEntry,
  jsonResponse,
  operationEntry,
  pageOf,
  renderConsole,
  requestedUrls,
  resultEntry,
  stubFetch,
  TASK_ID_A,
  taskDetail,
  taskSummary,
  OPERATION_ID_1,
  OPERATION_ID_2,
} from '../console-harness'

/**
 * S06-WP06-05-01. Консолидированный регресс независимости консоли владельца
 * (docs/spec/04-emulator-contract.md §«Независимая консоль владельца», П15.5–П15.6,
 * П19.4): один полный сеанс — независимый вход, обход всех журналов навигацией,
 * выход. Инварианты сеанса: все запросы строго под /management/api/, к внутреннему
 * API основного приложения (/api/) обращений нет, все чтения журналов — GET,
 * изменяющие вызовы сеанса — только явные команды владельца (здесь: auth login
 * и logout; журнальным endpoint'ам tasks/operations/executions/results/audit
 * изменяющих запросов не уходит).
 */

const JOURNAL_PREFIXES = [
  '/management/api/state',
  '/management/api/me',
  '/management/api/tasks',
  '/management/api/operations',
  '/management/api/executions',
  '/management/api/results',
  '/management/api/audit',
]

function sessionHandler() {
  return consoleDataHandler({
    tasks: pageOf([taskSummary(TASK_ID_A)]),
    taskDetail: taskDetail(TASK_ID_A),
    operations: pageOf([
      operationEntry(OPERATION_ID_1, TASK_ID_A),
      operationEntry(OPERATION_ID_2, TASK_ID_A, { outcome: 'TEMPORARY_ERROR' }),
    ]),
    executions: pageOf([executionEntry(1, TASK_ID_A)]),
    results: pageOf([resultEntry(1, '10000000-0000-4000-8000-00000000000a')]),
    audit: pageOf([auditEntry(1)]),
  })
}

describe('S06-WP06-05-01: полный сеанс владельца (контракт §независимая консоль, П15, П19.4)', () => {
  it('вход → все журналы → выход: запросы только под /management/api/, чтения журналов только GET, изменяющих запросов к журналам нет', async () => {
    const calls = stubFetch(async (url) => {
      if (url === '/management/api/me') {
        // один анонимный старт, после входа сессия действует до выхода
        return jsonResponse(
          { timestamp: '2026-12-09T00:00:00Z', status: 401, code: 'UNAUTHENTICATED', message: 'Сессия владельца отсутствует', path: url },
          401,
        )
      }
      if (url === '/management/api/auth/login') {
        return jsonResponse({ login: 'owner' })
      }
      if (url === '/management/api/auth/logout') {
        return new Response(null, { status: 204 })
      }
      return sessionHandler()(url)
    })
    renderConsole('/login')

    // Независимый вход: только логин и пароль владельца, форма основного приложения не используется
    fireEvent.change(await screen.findByLabelText(/логин владельца/i), { target: { value: 'owner' } })
    fireEvent.change(screen.getByLabelText(/^пароль$/i), { target: { value: 'owner-password' } })
    fireEvent.click(screen.getByRole('button', { name: 'Войти' }))
    expect(await screen.findByRole('heading', { name: 'Сводная панель эмулятора' })).toBeInTheDocument()

    // Обход всех журналов консоли навигацией в рамках одной серверной сессии
    const sections: Array<[string, string]> = [
      ['Внешние задания', 'Внешние задания'],
      ['Операции', 'Журнал входящих операций'],
      ['Исполнения', 'Журнал бизнес-исполнений'],
      ['Результаты', 'Журнал результатов и доставок'],
      ['Аудит', 'Внешний аудит действий'],
    ]
    for (const [linkName, heading] of sections) {
      fireEvent.click(screen.getByRole('link', { name: linkName }))
      expect(await screen.findByRole('heading', { name: heading })).toBeInTheDocument()
    }

    // Выход завершает серверную сессию эмулятора и возвращает на страницу входа
    fireEvent.click(screen.getByRole('button', { name: 'Выйти' }))
    expect(await screen.findByRole('heading', { name: 'Вход владельца' })).toBeInTheDocument()

    // --- Аудит всех запросов сеанса ---
    const urls = requestedUrls(calls)
    expect(urls.length).toBeGreaterThan(0)
    for (const url of urls) {
      // нет запросов к внутреннему API основного приложения
      expect(url.startsWith('/management/api/')).toBe(true)
      expect(url.startsWith('/api/')).toBe(false)
    }

    // сессия проверялась ровно один раз — при старте консоли
    expect(urls.filter((url) => url === '/management/api/me')).toHaveLength(1)

    // чтения журналов и сводки выполнялись только GET
    for (const call of calls) {
      const isJournalRead = JOURNAL_PREFIXES.some((prefix) => call.url.startsWith(prefix))
      if (isJournalRead) {
        expect(call.init?.method ?? 'GET').toBe('GET')
      }
    }

    // изменяющих запросов к журнальным endpoint'ам нет: единственные мутации сеанса — auth
    const mutations = calls.filter((call) => (call.init?.method ?? 'GET') !== 'GET')
    expect(mutations.map((call) => [call.init?.method, call.url])).toEqual([
      ['POST', '/management/api/auth/login'],
      ['POST', '/management/api/auth/logout'],
    ])

    // журнальные ресурсы не получали ни одного изменяющего запроса
    for (const call of mutations) {
      expect(call.url.startsWith('/management/api/tasks/')).toBe(false)
      expect(call.url.startsWith('/management/api/results')).toBe(false)
      expect(call.url.startsWith('/management/api/scenario')).toBe(false)
    }
  })
})
