import { execFile } from 'node:child_process'
import { promisify } from 'node:util'
import { expect, type APIRequestContext } from '@playwright/test'
import { getJson } from '../../../support/api'
import { CONSOLE_URL, type TrackedPage } from '../../../support/browser'
import { COMPOSE_PROJECT } from '../../../support/compose'

const execFileAsync = promisify(execFile)

/**
 * Package-helpers WP-05-01 (П15: независимость эмулятора и владельца).
 * Только дополнения к общим helpers (api.ts, browser.ts, compose.ts, db.ts,
 * delivery.ts), которые не меняются: фактическое состояние контейнеров
 * выделенного Compose-проекта (включая остановленные), статус ответа на
 * изменяющий запрос без разбора тела (формат 405 контуров эмулятора
 * контрактом не специфицирован), страница внешнего аудита консоли и
 * навигация по журналам консоли с фильтром по заданию.
 */

// ---------------------------------------------------------------------------
// Фактическое состояние контейнеров проекта (включая остановленные)
// ---------------------------------------------------------------------------

export interface ContainerState {
  /** docker status: running, exited, created и т.д. */
  status: string
  running: boolean
  /** Метка времени старта контейнера (RFC 3339 из inspect). */
  startedAt: string
}

/**
 * Состояние контейнера сервиса выделенного Compose-проекта. В отличие от
 * compose ps -q (только работающие контейнеры) используется docker ps --all
 * с фильтрами по compose-меткам, поэтому остановленные контейнеры видны.
 */
export async function containerState(service: string): Promise<ContainerState> {
  const { stdout: ids } = await execFileAsync('docker', [
    'ps',
    '--all',
    '--quiet',
    '--filter',
    `label=com.docker.compose.project=${COMPOSE_PROJECT}`,
    '--filter',
    `label=com.docker.compose.service=${service}`,
  ])
  const id = ids
    .trim()
    .split('\n')
    .filter((line) => line.length > 0)[0]
  if (!id) {
    throw new Error(`Контейнер сервиса ${service} проекта ${COMPOSE_PROJECT} не найден`)
  }
  const { stdout } = await execFileAsync('docker', [
    'inspect',
    '-f',
    '{{.State.Status}}|{{.State.Running}}|{{.State.StartedAt}}',
    id,
  ])
  const [status, running, startedAt] = stdout.trim().split('|')
  return { status, running: running === 'true', startedAt }
}

/** Проверяет фактическое состояние контейнера и возвращает его для дальнейших сверок. */
export async function expectContainerRunning(
  service: string,
  expected: boolean,
): Promise<ContainerState> {
  const state = await containerState(service)
  expect(
    state.running,
    `контейнер ${service} проекта ${COMPOSE_PROJECT} должен быть ` +
      `${expected ? 'запущен' : 'остановлен'} (фактический статус: ${state.status})`,
  ).toBe(expected)
  return state
}

// ---------------------------------------------------------------------------
// Попытки изменяющих запросов к API владельца
// ---------------------------------------------------------------------------

/**
 * Выполняет изменяющий запрос с необязательным подставным телом и возвращает
 * только HTTP-статус: тело ответа 405 контрактом эмулятора не специфицировано
 * (как в WP-04-15, role-matrix.spec.ts). Статус не проверяется здесь —
 * ожидание задаёт вызывающий код.
 */
export async function mutationAttemptStatus(
  ctx: APIRequestContext,
  method: 'POST' | 'PUT' | 'PATCH' | 'DELETE',
  path: string,
  data?: Record<string, unknown>,
): Promise<number> {
  const response = await ctx.fetch(path, {
    method,
    headers: {
      Accept: 'application/json',
      ...(data !== undefined ? { 'Content-Type': 'application/json' } : {}),
    },
    data: data !== undefined ? JSON.stringify(data) : undefined,
  })
  const status = response.status()
  await response.dispose()
  return status
}

// ---------------------------------------------------------------------------
// Внешний аудит консоли владельца
// ---------------------------------------------------------------------------

export interface OwnerAuditEntry {
  auditId: number
  occurredAt: string
  actor: string
  actorKind: 'USER' | 'SYSTEM'
  action: 'SCENARIO_CHANGED' | 'CORRECTED_RESULT_CREATED' | 'RESULTS_RELEASED' | 'RESULT_DELIVERED'
  scenario: string | null
  resultIds?: string[]
}

export interface Paged<T> {
  page: number
  size: number
  totalElements: number
  totalPages: number
  content: T[]
}

/** Страница внешнего аудита через прямой API консоли владельца (без прокси основного backend). */
export async function listOwnerAuditEntries(
  owner: APIRequestContext,
  action?: OwnerAuditEntry['action'],
): Promise<Paged<OwnerAuditEntry>> {
  const params = new URLSearchParams({ size: '100' })
  if (action) params.set('action', action)
  return getJson<Paged<OwnerAuditEntry>>(owner, `/management/api/audit?${params.toString()}`)
}

// ---------------------------------------------------------------------------
// Навигация по журналам консоли
// ---------------------------------------------------------------------------

/**
 * Открывает журнал операций или исполнений консоли и применяет фильтр по
 * businessTaskId через реальные controls страницы (как в WP-02-13).
 */
export async function openConsoleJournalFiltered(
  owner: TrackedPage,
  journal: 'operations' | 'executions',
  businessTaskId: string,
): Promise<void> {
  const heading =
    journal === 'operations' ? 'Журнал входящих операций' : 'Журнал бизнес-исполнений'
  await owner.page.goto(new URL(`/${journal}`, CONSOLE_URL).toString())
  await expect(owner.page.getByRole('heading', { level: 1, name: heading })).toBeVisible()
  await owner.page.getByLabel('Фильтр по businessTaskId').fill(businessTaskId)
  await owner.page.getByRole('button', { name: 'Применить', exact: true }).click()
}
