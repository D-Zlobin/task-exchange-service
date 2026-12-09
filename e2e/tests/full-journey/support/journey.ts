import { readFileSync } from 'node:fs'
import { expect, type APIRequestContext, type Page } from '@playwright/test'
import { BACKEND_URL, SERVICE_TOKEN, getJson, sendJson } from '../../support/api'
import { CONSOLE_URL, MAIN_UI_URL, type TrackedPage } from '../../support/browser'
import { waitFor, type ScenarioPreset } from '../../support/delivery'

export interface RawHttpResult {
  status: number
  body: unknown
  raw: string
}

/**
 * Helpers пакета WP-04-17 (полный функциональный путь всех ролей через UI).
 * Только реальные взаимодействия: браузерные действия в обоих UI (основной
 * SPA и независимая консоль владельца) и реальные HTTP API основного backend
 * и эмулятора. Прямой SQL не используется вовсе: всё бизнес-состояние
 * создаётся и проверяется через API/UI. Общие helpers (api.ts, browser.ts,
 * compose.ts, delivery.ts) переиспользуются без изменений; здесь — только
 * специфика полного пути: обработка входящих ошибок, отчёты/CSV, внешние
 * журналы, создание и упорядоченная доставка исправленного результата,
 * внешний аудит и read-only проверки руководителя.
 */

// ---------------------------------------------------------------------------
// Контрактные представления, специфичные для пакета
// ---------------------------------------------------------------------------

export interface InboundErrorItem {
  id: string
  receivedAt: string
  status: 'OPEN' | 'RESOLVED'
  errorClass: 'MALFORMED_PAYLOAD' | 'UNKNOWN_BUSINESS_TASK' | 'TEMPORARILY_UNPROCESSABLE' | 'UNAUTHENTICATED'
  businessTaskId: string | null
  operationId: string | null
  resultId: string | null
  message: string
  reprocessable: boolean
}

export interface InboundErrorDetails extends InboundErrorItem {
  sanitizedPayload: Record<string, unknown> | null
  diagnostics: string
  linkedBusinessTaskId: string | null
  processingHistory: Array<{
    at: string
    actor: string
    action: 'RECEIVED' | 'REPROCESS_ATTEMPTED' | 'REPROCESS_SUCCEEDED' | 'RESOLVED'
    message?: string | null
    reason?: string | null
  }>
}

export interface PageOf<T> {
  page: number
  size: number
  totalElements: number
  totalPages: number
  content: T[]
}

export interface ExternalAuditEntry {
  auditId: number
  occurredAt: string
  actor: string
  actorKind: 'USER' | 'SYSTEM'
  action: 'SCENARIO_CHANGED' | 'CORRECTED_RESULT_CREATED' | 'RESULTS_RELEASED' | 'RESULT_DELIVERED'
  scenario: string | null
  resultIds: string[] | null
}

export interface ExternalResultEntry {
  resultId: string
  businessTaskId: string
  operationId: string | null
  outcome: 'SUCCESS' | 'FAILURE'
  source: 'EXECUTION' | 'CORRECTED'
  sequence: number
  occurredAt: string
  delivery: { status: string; attempts: number }
}

export interface HistoryEntryView {
  at: string
  type: string
  author: string
  message?: string
  reason?: string | null
  resultId?: string | null
}

// ---------------------------------------------------------------------------
// Консоль владельца: пресет, журнал результатов, исправленный результат, release
// ---------------------------------------------------------------------------

/** Глобально выбирает пресет через реальный UI консоли; no-op, если уже активен. */
export async function selectPresetThroughConsoleUi(
  owner: TrackedPage,
  preset: ScenarioPreset,
): Promise<void> {
  await owner.page.goto(CONSOLE_URL)
  await expect(
    owner.page.getByRole('heading', { level: 1, name: 'Сводная панель эмулятора' }),
  ).toBeVisible()
  const radio = owner.page.getByRole('radio', { name: new RegExp(preset) })
  if (await radio.isChecked()) return
  await radio.check()
  await owner.page.getByRole('button', { name: 'Изменить пресет' }).click()
  await expect(
    owner.page.getByRole('alertdialog', { name: 'Подтверждение смены глобального пресета' }),
  ).toBeVisible()
  await owner.page.getByRole('button', { name: 'Подтвердить смену пресета' }).click()
  await expect(owner.page.getByRole('status').filter({ hasText: 'применён' })).toBeVisible()
  await expect(owner.page.locator('p').filter({ hasText: 'Сейчас активен:' })).toContainText(preset)
}

/** Открывает журнал результатов консоли с фильтром по заданию и ждёт таблицу. */
export async function openConsoleResultsFiltered(
  owner: TrackedPage,
  businessTaskId: string,
): Promise<void> {
  await owner.page.goto(new URL(`/results?businessTaskId=${businessTaskId}`, CONSOLE_URL).toString())
  await expect(
    owner.page.getByRole('heading', { level: 1, name: 'Журнал результатов и доставок' }),
  ).toBeVisible()
  await expect(owner.page.getByLabel('Фильтр по businessTaskId')).toHaveValue(businessTaskId)
}

/** Ждёт строку результата в отфильтрованном журнале консоли (перечитывая страницу). */
export async function waitConsoleResultRow(
  owner: TrackedPage,
  resultId: string,
  timeoutMs = 60_000,
): Promise<void> {
  await waitFor(
    `строка результата ${resultId} в журнале консоли`,
    async () => {
      await owner.page.reload()
      const row = owner.page.locator('tbody tr', { hasText: resultId })
      return (await row.count()) === 1 ? row.first() : null
    },
    { timeoutMs, intervalMs: 1_000 },
  )
}

export interface CorrectedResultInput {
  outcome: 'SUCCESS' | 'FAILURE'
  payload?: Record<string, unknown>
  errorMessage?: string
  occurredAtUtc: Date
}

/** Форматирует момент для datetime-local поля консоли (значение трактуется как UTC). */
export function utcDateTimeLocalValue(moment: Date): string {
  return moment.toISOString().slice(0, 19)
}

/**
 * Создаёт исправленный результат через реальную форму консоли (WP-04-13):
 * проверка задания, исход/payload/errorMessage, явный occurredAt (UTC) и
 * подтверждение новой записью. Возвращает resultId созданной записи.
 */
export async function createCorrectedResultThroughConsole(
  owner: TrackedPage,
  businessTaskId: string,
  input: CorrectedResultInput,
): Promise<string> {
  const taskInput = owner.page.getByLabel('BusinessTaskId задания для исправления')
  await taskInput.fill(businessTaskId)
  await owner.page.getByRole('button', { name: 'Проверить задание' }).click()
  await expect(owner.page.getByText('Бизнес-исполнение завершено:')).toBeVisible({ timeout: 30_000 })

  if (input.outcome === 'SUCCESS') {
    await owner.page.getByRole('radio', { name: 'Успех (SUCCESS)' }).check()
    await owner.page
      .getByLabel('Payload успешного результата (JSON-объект)')
      .fill(JSON.stringify(input.payload ?? {}))
  } else {
    await owner.page.getByRole('radio', { name: 'Ошибка исполнения (FAILURE)' }).check()
    await owner.page
      .getByLabel(/Понятное сообщение об ошибке исполнения/)
      .fill(input.errorMessage ?? '')
  }
  await owner.page
    .getByLabel('Время наступления исхода occurredAt (UTC)')
    .fill(utcDateTimeLocalValue(input.occurredAtUtc))

  await owner.page.getByRole('button', { name: 'Создать исправленный результат' }).click()
  const created = owner.page
    .locator('div.state-block[role="status"]')
    .filter({ hasText: 'Исправленный результат создан новой записью' })
  await expect(created).toBeVisible({ timeout: 30_000 })
  await expect(created).toContainText('повторного бизнес-исполнения не было')
  const resultId = (await created.locator('code').first().textContent())?.trim()
  expect(resultId, 'resultId созданного исправленного результата').toMatch(/^[0-9a-f-]{36}$/)
  return resultId as string
}

/** Отмечает ожидающий (PENDING) результат в таблице журнала консоли. */
export async function selectConsoleResultForRelease(
  owner: TrackedPage,
  resultId: string,
): Promise<void> {
  const checkbox = owner.page.getByRole('checkbox', {
    name: `Выбрать результат ${resultId} к ручной доставке`,
  })
  await expect(checkbox, `результат ${resultId} доступен к ручной доставке`).toBeVisible()
  await checkbox.check()
}

/** Формирует и подтверждает команду ручной доставки; проверяет явный порядок очереди. */
export async function confirmReleaseThroughConsole(
  owner: TrackedPage,
  expectedOrder: string[],
): Promise<void> {
  const queue = owner.page.getByRole('list', { name: 'Очередь ручной доставки' })
  await expect(queue.locator('li')).toHaveCount(expectedOrder.length)
  for (let index = 0; index < expectedOrder.length; index++) {
    await expect(queue.locator('li').nth(index)).toContainText(expectedOrder[index])
  }
  await owner.page
    .getByRole('button', { name: `Подготовить команду доставки (${expectedOrder.length})` })
    .click()
  const dialog = owner.page.getByRole('alertdialog', {
    name: 'Подтверждение ручной доставки результатов',
  })
  await expect(dialog).toBeVisible()
  const orderList = dialog.getByRole('list', { name: 'Порядок доставки команды' })
  for (let index = 0; index < expectedOrder.length; index++) {
    await expect(orderList.locator('li').nth(index)).toContainText(expectedOrder[index])
  }
  await dialog.getByRole('button', { name: 'Подтвердить доставку' }).click()
  await expect(
    owner.page.getByRole('status').filter({ hasText: `Доставлено результатов: ${expectedOrder.length}` }),
  ).toBeVisible({ timeout: 30_000 })
}

// ---------------------------------------------------------------------------
// Основной SPA: создание задания, карточки, отчёт и CSV
// ---------------------------------------------------------------------------

/** Создаёт задание через реальный UI инициатора; возвращает businessTaskId. */
export async function createTaskThroughUi(
  initiator: TrackedPage,
  title: string,
  description = `${title} — описание`,
): Promise<string> {
  await initiator.page.goto(new URL('/tasks/new', MAIN_UI_URL).toString())
  await expect(initiator.page).toHaveURL(/\/tasks\/new\?draftId=[0-9a-f-]{36}$/)
  await initiator.page.getByLabel('Название').fill(title)
  await initiator.page.getByLabel('Описание').fill(description)
  await initiator.page.getByRole('button', { name: 'Создать задание', exact: true }).click()
  await expect(
    initiator.page.getByRole('heading', { level: 2, name: 'Задание создано' }),
  ).toBeVisible({ timeout: 30_000 })
  const href = await initiator.page.getByRole('link', { name: 'Перейти к заданию' }).getAttribute('href')
  expect(href).toMatch(/^\/tasks\/[0-9a-f-]{36}$/)
  return href!.slice('/tasks/'.length)
}

/** Открывает карточку инициатора и ждёт её заголовок. */
export async function openInitiatorCard(initiator: TrackedPage, taskId: string): Promise<void> {
  await initiator.page.goto(new URL(`/tasks/${taskId}`, MAIN_UI_URL).toString())
  await expect(initiator.page.locator('article.task-card')).toBeVisible()
}

/** Открывает техническую карточку оператора по идентификатору. */
export async function openOperatorCard(
  operator: TrackedPage,
  businessTaskId: string,
  title: string,
): Promise<void> {
  await operator.page.goto(new URL(`/operator/tasks/${businessTaskId}`, MAIN_UI_URL).toString())
  await expect(operator.page.getByRole('heading', { level: 1, name: title })).toBeVisible()
}

/** Открывает общий отчёт фактического успеха текущей роли. */
export async function openExecutionReport(page: Page): Promise<void> {
  await page.goto(new URL('/reports/executions', MAIN_UI_URL).toString())
  await expect(
    page.getByRole('heading', { level: 1, name: 'Отчёт фактического успеха' }),
  ).toBeVisible()
}

/** Ждёт, пока отчёт покажет задание с уникальным названием (перечитывая страницу). */
export async function waitReportShowsTask(
  tracked: TrackedPage,
  title: string,
  businessTaskId: string,
  timeoutMs = 60_000,
): Promise<void> {
  const list = tracked.page.getByRole('list', { name: 'Задания отчёта фактического успеха' })
  await waitFor(
    `отчёт показывает задание "${title}"`,
    async () => {
      await tracked.page.reload()
      const item = list.locator('li', { hasText: title })
      return (await item.count()) === 1 && (await item.first().textContent())?.includes(businessTaskId)
        ? item.first()
        : null
    },
    { timeoutMs, intervalMs: 1_000 },
  )
}

/** Скачивает CSV через реальную кнопку отчёта и возвращает имя файла и содержимое. */
export async function downloadReportCsv(page: Page): Promise<{ filename: string; content: string }> {
  const downloadPromise = page.waitForEvent('download', { timeout: 30_000 })
  await page.getByRole('button', { name: 'Выгрузить CSV' }).click()
  const download = await downloadPromise
  const path = await download.path()
  expect(path, 'CSV сохранён браузером').toBeTruthy()
  return { filename: download.suggestedFilename(), content: readFileSync(path!, 'utf8') }
}

// ---------------------------------------------------------------------------
// Входящие ошибки: реальные callback-сообщения и UI оператора
// ---------------------------------------------------------------------------

/**
 * Реальная отправка callback-сообщения на /api/integration/results с заданным
 * сервисным токеном (валидным или заведомо неверным). Возвращает сырой ответ.
 */
export async function sendIntegrationCallback(
  body: unknown,
  token: string = SERVICE_TOKEN,
): Promise<RawHttpResult> {
  const response = await fetch(`${BACKEND_URL}/api/integration/results`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'application/json',
      'X-Service-Token': token,
    },
    body: JSON.stringify(body),
  })
  const raw = await response.text()
  let parsed: unknown = null
  try {
    parsed = raw === '' ? null : JSON.parse(raw)
  } catch {
    parsed = null
  }
  return { status: response.status, body: parsed, raw }
}

/** Реестр входящих ошибок через API оператора с фильтрами контракта. */
export async function listInboundErrors(
  operator: APIRequestContext,
  params: { status?: string; errorClass?: string; businessTaskId?: string; query?: string } = {},
): Promise<PageOf<InboundErrorItem>> {
  const search = new URLSearchParams()
  if (params.status) search.set('status', params.status)
  if (params.errorClass) search.set('errorClass', params.errorClass)
  if (params.businessTaskId) search.set('businessTaskId', params.businessTaskId)
  if (params.query) search.set('query', params.query)
  search.set('size', '100')
  return getJson<PageOf<InboundErrorItem>>(operator, `/api/operator/inbound-errors?${search}`)
}

/** Карточка входящей ошибки через API оператора. */
export async function getInboundErrorDetails(
  operator: APIRequestContext,
  errorId: string,
): Promise<InboundErrorDetails> {
  return getJson<InboundErrorDetails>(operator, `/api/operator/inbound-errors/${errorId}`)
}

/** Находит запись реестра по классу и маркеру в диагностике/идентификаторах. */
export async function findInboundError(
  operator: APIRequestContext,
  errorClass: InboundErrorItem['errorClass'],
  marker: string,
  timeoutMs = 30_000,
): Promise<InboundErrorItem> {
  return waitFor(
    `входящая ошибка класса ${errorClass} с маркером ${marker}`,
    async () => {
      const page = await listInboundErrors(operator, { errorClass, query: marker })
      return page.content.find((item) => item.errorClass === errorClass) ?? null
    },
    { timeoutMs, intervalMs: 500 },
  )
}

/**
 * Новейшая открытая ошибка заданного класса через API оператора (реестр по
 * умолчанию отсортирован receivedAt,desc — первой идёт последняя запись).
 */
export async function newestOpenInboundError(
  operator: APIRequestContext,
  errorClass: InboundErrorItem['errorClass'],
): Promise<InboundErrorItem> {
  const page = await listInboundErrors(operator, { errorClass, status: 'OPEN' })
  expect(page.content.length, `есть открытая ошибка класса ${errorClass}`).toBeGreaterThan(0)
  return page.content[0]
}

/**
 * Открывает карточку входящей ошибки через реальный реестр UI оператора:
 * фильтр по классу (и по заданию, когда он задан), переход по ссылке записи.
 * Порядок реестра — receivedAt,desc, поэтому при нескольких записях класса
 * выбирается новейшая; её идентификатор сверяется с ожидаемым.
 */
export async function openInboundErrorThroughRegistry(
  operator: TrackedPage,
  options: {
    classLabel: string
    expectedErrorId: string
    businessTaskId?: string
  },
): Promise<void> {
  await operator.page.goto(new URL('/inbound-errors', MAIN_UI_URL).toString())
  await expect(
    operator.page.getByRole('heading', { level: 1, name: 'Входящие ошибки' }),
  ).toBeVisible()
  if (options.businessTaskId) {
    await operator.page.getByLabel('Идентификатор задания (UUID)').fill(options.businessTaskId)
    await operator.page.getByRole('button', { name: 'Найти', exact: true }).click()
  }
  await operator.page.getByLabel('Класс ошибки').selectOption({ label: options.classLabel })
  const links = operator.page
    .getByRole('list', { name: 'Входящие ошибки' })
    .getByRole('link', { name: options.classLabel, exact: true })
  await expect(links.first(), `запись класса «${options.classLabel}» в реестре`).toBeVisible({
    timeout: 30_000,
  })
  await links.first().click()
  await expect(
    operator.page.getByRole('heading', { level: 1, name: 'Входящая ошибка' }),
  ).toBeVisible()
  await expect(operator.page.getByText(`Запись ${options.expectedErrorId}`)).toBeVisible()
}

// ---------------------------------------------------------------------------
// Внешний сервис (прокси основного backend) и аудит
// ---------------------------------------------------------------------------

/** Внешний журнал результатов через прокси основного backend. */
export async function listExternalResults(
  ctx: APIRequestContext,
  businessTaskId: string,
): Promise<PageOf<ExternalResultEntry>> {
  return getJson<PageOf<ExternalResultEntry>>(
    ctx,
    `/api/external-service/results?businessTaskId=${businessTaskId}&size=100`,
  )
}

/** Внешний аудит через прокси основного backend с фильтром по действию. */
export async function listExternalAudit(
  ctx: APIRequestContext,
  action?: ExternalAuditEntry['action'],
): Promise<PageOf<ExternalAuditEntry>> {
  const search = new URLSearchParams({ size: '100', sort: 'occurredAt,desc' })
  if (action) search.set('action', action)
  return getJson<PageOf<ExternalAuditEntry>>(ctx, `/api/external-service/audit?${search}`)
}

/**
 * Один ручной запуск сверки оператором; конфликт параллельного запуска (409)
 * не является ошибкой — запуск повторяется следующей итерацией ожидания.
 */
export async function tryManualReconciliation(
  operator: APIRequestContext,
): Promise<{ status: number; fetchedResults: number | null }> {
  const result = await sendJson(operator, 'POST', '/api/operator/reconciliation/run')
  if (result.status === 409) {
    return { status: 409, fetchedResults: null }
  }
  expect(result.status, `ручная сверка → ${result.status} (${result.raw})`).toBe(202)
  const run = result.body as { fetchedResults: number }
  return { status: 202, fetchedResults: run.fetchedResults }
}

/**
 * Дожидается «тишины» сверки: запуск, прочитавший 0 результатов, означает,
 * что курсор прошёл все внешние результаты и новых получений (включая дубли
 * сверки) больше не появится — дальнейшие проверки итогового состояния
 * детерминированы.
 */
export async function settleReconciliation(
  operator: APIRequestContext,
  timeoutMs = 90_000,
): Promise<void> {
  await waitFor(
    'сверка прошла все внешние результаты (fetchedResults = 0)',
    async () => {
      const attempt = await tryManualReconciliation(operator)
      if (attempt.status === 409) return null
      return attempt.fetchedResults === 0 ? true : null
    },
    { timeoutMs, intervalMs: 1_000 },
  )
}

/** Явная ошибка чтения внешнего сервиса с временем последнего успешного чтения. */
export async function expectExternalReadErrorVisible(page: Page): Promise<void> {
  const alert = page.getByRole('alert').filter({ hasText: 'Внешний сервис недоступен' })
  await expect(alert).toBeVisible({ timeout: 30_000 })
  await expect(alert).toContainText('Последнее успешное чтение:')
}

// ---------------------------------------------------------------------------
// Read-only проверки руководителя
// ---------------------------------------------------------------------------

/** Изменяющие действия, которых не должно быть у руководителя ни на одном экране. */
const MUTATING_CONTROL_NAMES = [
  'Создать задание',
  'Создать исправленную копию',
  'Повторить',
  'Считать выполненным',
  'Подтвердить закрытие',
  'Запустить сверку',
  'Повторить обработку',
  'Отметить решённой',
  'Подтвердить решение',
  'Изменить пресет',
  'Подтвердить смену пресета',
  'Создать исправленный результат',
  'Подтвердить доставку',
] as const

/** Проверяет отсутствие изменяющих controls в основном содержимом страницы. */
export async function expectNoMutatingControls(page: Page, context: string): Promise<void> {
  const main = page.locator('main').first()
  await expect(main, `${context}: основное содержимое страницы отображается`).toBeVisible()
  for (const name of MUTATING_CONTROL_NAMES) {
    await expect(
      main.getByRole('button', { name, exact: true }),
      `${context}: отсутствует изменяющее действие «${name}»`,
    ).toHaveCount(0)
  }
}

// ---------------------------------------------------------------------------
// Прочее
// ---------------------------------------------------------------------------

/** История задания через API (инициатор — своё, руководитель — любое). */
export async function getTaskHistory(
  ctx: APIRequestContext,
  businessTaskId: string,
): Promise<PageOf<HistoryEntryView>> {
  return getJson<PageOf<HistoryEntryView>>(
    ctx,
    `/api/tasks/${businessTaskId}/history?size=100`,
  )
}
