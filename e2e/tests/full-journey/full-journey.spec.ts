import { randomUUID } from 'node:crypto'
import { expect, test } from '@playwright/test'
import {
  disposeAll,
  getJson,
  loginMainContext,
  loginOwnerContext,
  SERVICE_TOKEN,
} from '../support/api'
import {
  CONSOLE_URL,
  EMULATOR_URL,
  INTERNAL_USERS,
  MAIN_UI_URL,
  isConsoleHttpStatus,
  loginInternal,
  loginOwner,
  newTrackedPage,
} from '../support/browser'
import { ALL_SERVICES, compose, ensureServicesUp, waitHttpGone } from '../support/compose'
import {
  createTask,
  listEmulatorResults,
  listOperatorResults,
  setScenario,
  waitFor,
  waitForActualOutcome,
  type EmulatorResultEntry,
} from '../support/delivery'
import {
  confirmReleaseThroughConsole,
  createCorrectedResultThroughConsole,
  createTaskThroughUi,
  downloadReportCsv,
  expectExternalReadErrorVisible,
  expectNoMutatingControls,
  findInboundError,
  getInboundErrorDetails,
  getTaskHistory,
  listExternalAudit,
  listExternalResults,
  newestOpenInboundError,
  openConsoleResultsFiltered,
  openExecutionReport,
  openInboundErrorThroughRegistry,
  openInitiatorCard,
  openOperatorCard,
  selectConsoleResultForRelease,
  selectPresetThroughConsoleUi,
  sendIntegrationCallback,
  settleReconciliation,
  waitConsoleResultRow,
  waitReportShowsTask,
} from './support/journey'

/**
 * WP-04-17: полный функциональный путь всех четырёх ролей через реальные UI
 * (основной SPA и независимая консоль владельца) на живом Docker Compose.
 * Покрываются оставшиеся сценарии шага 4: инициатор (результат, ошибка
 * исправленного результата, исправленная копия, собственный отчёт и CSV),
 * оператор (входящие ошибки reprocess/resolve, ручная сверка, внешние
 * журналы, общий отчёт), руководитель (dashboard, реестры, история, ошибки,
 * сверка, внешние журналы и отчёт строго read-only), владелец (создание
 * исправленного результата, доставка в выбранном порядке, внешний аудит) и
 * сопоставление внешних result/audit ID с внутренней историей обеими
 * наблюдающими ролями. Отдельный сценарий — явная ошибка чтения и
 * lastSuccessfulReadAt при физически остановленном эмуляторе.
 *
 * Правила пакета: никакого SQL (всё состояние создаётся и проверяется через
 * API/UI), никакого пересоздания сервисов внутри сценариев (только
 * stop/start эмулятора в сценарии недоступности с восстановлением в finally),
 * уникальные UUID/названия на запуск — повторный прогон не требует ручной
 * очистки. Глобальный пресет после каждого теста возвращается в NORMAL.
 */

const RUN = randomUUID().slice(0, 8)
const FRAGMENT = `E2E-WP0417-${RUN}`

interface DashboardView {
  totalTasks: number
  pendingTasks: number
  actionRequiredTasks: number
  manuallyClosedTasks: number
  succeededTasks: number
  executionErrorTasks: number
}

test.beforeAll(async () => {
  await ensureServicesUp(ALL_SERVICES)
})

test.afterEach(async () => {
  // Восстановление окружения после любого исхода теста: все сервисы подняты,
  // глобальный пресет возвращён в NORMAL через реальный management API.
  await ensureServicesUp(ALL_SERVICES)
  const owner = await loginOwnerContext()
  try {
    await setScenario(owner, 'NORMAL')
  } finally {
    await disposeAll([owner])
  }
})

test('1. Инициатор: результат, ошибка исправленного результата, собственный отчёт и CSV', async ({
  browser,
}) => {
  test.setTimeout(300_000)
  const owner = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  const initiator = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  const title = `${FRAGMENT} initiator-report`
  const correctedMessage = `Владелец отклонил данные после дополнительной проверки (${RUN})`
  try {
    await loginOwner(owner)
    await selectPresetThroughConsoleUi(owner, 'NORMAL')
    await loginInternal(initiator, INTERNAL_USERS.initiator)
    const taskId = await createTaskThroughUi(initiator, title)
    await openInitiatorCard(initiator, taskId)

    // Нормальный путь: приём подтверждён, затем фактический успех с содержимым.
    const acceptance = initiator.page.getByRole('region', { name: 'Приём задания' })
    const actual = initiator.page.getByRole('region', { name: 'Фактический результат' })
    await expect(acceptance).toContainText('Приём подтверждён', { timeout: 60_000 })
    await expect(actual).toContainText('Исполнение завершилось успешно', { timeout: 60_000 })
    await expect(actual.locator('pre')).toBeVisible()
    await expect(initiator.page.locator('.task-status--done')).toHaveText('Выполнено')

    // Собственный отчёт (scope=mine): без фильтра по инициатору, задание присутствует.
    await openExecutionReport(initiator.page)
    await expect(
      initiator.page.getByText(
        'Отчёт по вашим заданиям с актуальным подтверждённым успешным результатом.',
      ),
    ).toBeVisible()
    await expect(initiator.page.getByLabel('Инициатор')).toHaveCount(0)
    await waitReportShowsTask(initiator, title, taskId)

    // CSV выгружается браузером и содержит ту же запись (тот же dataset).
    const csv = await downloadReportCsv(initiator.page)
    expect(csv.filename).toBe('executions-report.csv')
    expect(csv.content).toContain(
      'businessTaskId,title,initiatorLogin,occurredAt,succeededAt,manualClosePreceded,manualClosedAt,manualCloseReason',
    )
    expect(csv.content).toContain(`${taskId},${title},initiator,`)

    // Владелец создаёт исправленный результат с ошибкой исполнения (П05.7):
    // при NORMAL он доставляется автоматически.
    await openConsoleResultsFiltered(owner, taskId)
    const correctedId = await createCorrectedResultThroughConsole(owner, taskId, {
      outcome: 'FAILURE',
      errorMessage: correctedMessage,
      occurredAtUtc: new Date(),
    })
    expect(correctedId).toMatch(/^[0-9a-f-]{36}$/)

    // Инициатор видит понятную ошибку без stack trace и секретов, зелёный
    // приём сохраняется; актуальный успех отменён — задание исчезает из отчёта.
    await openInitiatorCard(initiator, taskId)
    await expect(actual).toContainText('Исполнение завершилось ошибкой', { timeout: 60_000 })
    await expect(actual).toContainText(correctedMessage)
    await expect(actual).not.toContainText(/Exception|stackTrace|at com\.secreate|X-Service-Token/)
    await expect(acceptance).toContainText('Приём подтверждён')
    await expect(initiator.page.locator('.task-status--done')).toHaveText('Выполнено')

    await openExecutionReport(initiator.page)
    await waitFor(
      'отчёт исключил задание после актуальной ошибки исполнения',
      async () => {
        await initiator.page.reload()
        const items = initiator.page
          .getByRole('list', { name: 'Задания отчёта фактического успеха' })
          .locator('li', { hasText: title })
        return (await items.count()) === 0 ? true : null
      },
      { timeoutMs: 60_000, intervalMs: 1_000 },
    )
    const csvAfter = await downloadReportCsv(initiator.page)
    expect(csvAfter.content).not.toContain(taskId)

    owner.assertClean('владелец: исправленный результат')
    initiator.assertClean('инициатор: отчёт и ошибка результата')
  } finally {
    await Promise.all([owner.page.context().close(), initiator.page.context().close()])
  }
})

test('2. Инициатор: постоянный отказ, исправленная копия и её успешная доставка', async ({
  browser,
}) => {
  test.setTimeout(300_000)
  const owner = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  const initiator = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  const title = `${FRAGMENT} corrected-copy`
  try {
    await loginOwner(owner)
    await selectPresetThroughConsoleUi(owner, 'PERMANENT_CONTENT_REJECTION')
    await loginInternal(initiator, INTERNAL_USERS.initiator)
    const originalId = await createTaskThroughUi(initiator, title)
    await openInitiatorCard(initiator, originalId)

    // Постоянная ошибка содержимого: требуется исправленная копия.
    const required = initiator.page.getByRole('region', { name: 'Требуемое действие' })
    await expect(required).toContainText('Требуется исправленная копия', { timeout: 60_000 })
    await expect(initiator.page.locator('.task-status--action')).toHaveText('Требуется моё действие')

    // Создание исправленной копии через UI: новый черновик со ссылкой на оригинал.
    await required.getByRole('button', { name: 'Создать исправленную копию' }).click()
    await expect(initiator.page).toHaveURL(/\/tasks\/new\?draftId=[0-9a-f-]{36}$/)
    await expect(initiator.page.getByRole('note')).toContainText(
      `Исправленная копия задания ${originalId}`,
    )
    await expect(initiator.page.getByLabel('Название')).toHaveValue(title)

    // Копия отправляется после возврата NORMAL (П08.6): иначе её первая же
    // доставка попала бы под тот же постоянный отказ.
    await selectPresetThroughConsoleUi(owner, 'NORMAL')
    const copyTitle = `${title} fixed`
    await initiator.page.getByLabel('Название').fill(copyTitle)
    await initiator.page.getByRole('button', { name: 'Создать задание', exact: true }).click()
    await expect(
      initiator.page.getByRole('heading', { level: 2, name: 'Задание создано' }),
    ).toBeVisible({ timeout: 30_000 })
    const copyHref = await initiator.page
      .getByRole('link', { name: 'Перейти к заданию' })
      .getAttribute('href')
    const copyId = copyHref!.slice('/tasks/'.length)
    expect(copyId, 'копия — новое самостоятельное задание').not.toBe(originalId)

    // Копия доставляется успешно; оригинал не изменился.
    await openInitiatorCard(initiator, copyId)
    await expect(
      initiator.page.getByRole('region', { name: 'Фактический результат' }),
    ).toContainText('Исполнение завершилось успешно', { timeout: 60_000 })
    await expect(
      initiator.page.locator('article.task-card .task-card__meta').filter({
        hasText: 'Исправленная копия задания',
      }),
    ).toBeVisible()
    await expect(
      initiator.page.getByRole('link', { name: originalId, exact: true }),
    ).toBeVisible()

    await openInitiatorCard(initiator, originalId)
    await expect(required).toContainText('Требуется исправленная копия')
    await expect(
      initiator.page.getByRole('region', { name: 'Фактический результат' }),
    ).toContainText('Фактический результат ещё не получен')

    // Копия присутствует в собственном отчёте инициатора.
    await openExecutionReport(initiator.page)
    await waitReportShowsTask(initiator, copyTitle, copyId)

    owner.assertClean('владелец: смена пресетов')
    initiator.assertClean('инициатор: исправленная копия')
  } finally {
    await Promise.all([owner.page.context().close(), initiator.page.context().close()])
  }
})

test('3. Оператор: входящие ошибки reprocess/resolve, ручная сверка, внешние журналы, общий отчёт', async ({
  browser,
}) => {
  test.setTimeout(300_000)
  const operator = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  const title = `${FRAGMENT} operator-flow`
  const resolveReason = `Причина устранена вручную оператором (${RUN})`
  const unauthResolveReason = `Неаутентифицированное сообщение отклонено без обработки (${RUN})`
  const malformedResultId = randomUUID()
  const initiator = await loginMainContext('initiator')
  const operatorCtx = await loginMainContext('operator')
  try {
    // Реальное задание с успешным результатом — общий отчёт и проверка, что
    // ошибочные сообщения не меняют бизнес-состояние.
    const task = await createTask(initiator.ctx, title, `${title} — описание`)
    const taskId = task.businessTaskId
    await waitForActualOutcome(operatorCtx.ctx, taskId, 'SUCCESS', 60_000)

    // П09: повреждённое сообщение (нет обязательного outcome) и сообщение с
    // неверным сервисным токеном — оба попадают в реестр входящих ошибок.
    const malformed = await sendIntegrationCallback({
      resultId: malformedResultId,
      businessTaskId: taskId,
      source: 'EXECUTION',
      occurredAt: new Date().toISOString(),
      sequence: 1,
      payload: { note: `повреждённое сообщение ${RUN}` },
    })
    expect(malformed.status, `повреждённое сообщение отклонено (${malformed.raw})`).toBe(400)
    const unauthenticated = await sendIntegrationCallback(
      {
        resultId: randomUUID(),
        businessTaskId: taskId,
        source: 'EXECUTION',
        outcome: 'SUCCESS',
        occurredAt: new Date().toISOString(),
        sequence: 2,
        payload: { note: `неаутентифицированное сообщение ${RUN}` },
      },
      `wrong-token-${RUN}`,
    )
    expect(unauthenticated.status, 'сообщение с неверным токеном отклонено').toBe(401)

    const malformedError = await findInboundError(operatorCtx.ctx, 'MALFORMED_PAYLOAD', taskId)
    expect(malformedError.resultId).toBe(malformedResultId)
    expect(malformedError.reprocessable).toBe(true)
    const unauthError = await newestOpenInboundError(operatorCtx.ctx, 'UNAUTHENTICATED')
    expect(unauthError.reprocessable, 'неаутентифицированное сообщение не обрабатывается').toBe(false)
    expect(unauthError.businessTaskId, 'запись без business_task_id присутствует в реестре').toBeNull()

    await loginInternal(operator, INTERNAL_USERS.operator)

    // Карточка повреждённого сообщения: очищенный payload, диагностика, связи.
    await openInboundErrorThroughRegistry(operator, {
      classLabel: 'Повреждённое сообщение',
      expectedErrorId: malformedError.id,
      businessTaskId: taskId,
    })
    await expect(operator.page.getByText(SERVICE_TOKEN)).toHaveCount(0)
    const payloadRegion = operator.page.getByRole('region', { name: 'Очищенный payload' })
    await expect(payloadRegion).toContainText(malformedResultId)
    await expect(payloadRegion).toContainText(`повреждённое сообщение ${RUN}`)
    const linkedRegion = operator.page.getByRole('region', { name: 'Связанные идентификаторы' })
    await expect(linkedRegion).toContainText(taskId)
    await expect(
      operator.page.getByRole('region', { name: 'Диагностика ошибки' }),
    ).toContainText('Открыта')

    // Reprocess сохранённого сообщения: причина не устранена (схема по-прежнему
    // нарушена), попытка фиксируется явно, ошибка остаётся открытой.
    await operator.page.getByRole('button', { name: 'Повторить обработку' }).click()
    await expect(operator.page.getByRole('alert')).toContainText(
      'Повторная обработка не выполнена: ошибка остаётся открытой',
    )
    const historyRegion = operator.page.getByRole('region', { name: 'История обработки' })
    await expect(historyRegion).toContainText('Получено')
    await expect(historyRegion).toContainText('Попытка повторной обработки')

    // Ручное разрешение требует причину; после решения действия недоступны.
    await operator.page.getByRole('button', { name: 'Отметить решённой' }).click()
    const resolveForm = operator.page.getByRole('form', { name: 'Ручное разрешение входящей ошибки' })
    await resolveForm.getByRole('button', { name: 'Подтвердить решение' }).click()
    await expect(resolveForm.getByRole('alert')).toContainText('Укажите причину решения')
    await resolveForm.getByLabel('Причина решения (обязательно)').fill(resolveReason)
    await resolveForm.getByRole('button', { name: 'Подтвердить решение' }).click()
    await expect(
      operator.page.getByRole('region', { name: 'Диагностика ошибки' }),
    ).toContainText('Решена', { timeout: 30_000 })
    await expect(historyRegion).toContainText('Отмечена решённой')
    await expect(historyRegion).toContainText(resolveReason)
    await expect(historyRegion).toContainText('operator')
    await expect(operator.page.getByRole('button', { name: 'Повторить обработку' })).toBeDisabled()
    await expect(operator.page.getByRole('button', { name: 'Отметить решённой' })).toBeDisabled()

    // Серверное состояние подтверждает UI: история без переписывания прошлого.
    const resolvedDetails = await getInboundErrorDetails(operatorCtx.ctx, malformedError.id)
    expect(resolvedDetails.status).toBe('RESOLVED')
    expect(resolvedDetails.processingHistory.map((entry) => entry.action)).toEqual([
      'RECEIVED',
      'REPROCESS_ATTEMPTED',
      'RESOLVED',
    ])
    // Бизнес-состояние задания не изменилось ни повреждённым сообщением, ни
    // попыткой обработки: все получения — только исходный результат задания.
    const receipts = await listOperatorResults(operatorCtx.ctx, taskId)
    expect(receipts.length).toBeGreaterThanOrEqual(1)
    expect(receipts.every((entry) => entry.resultId !== malformedResultId)).toBe(true)
    await waitForActualOutcome(operatorCtx.ctx, taskId, 'SUCCESS', 15_000)

    // Неаутентифицированное сообщение: обработка в обход проверки запрещена,
    // доступно только ручное разрешение с причиной.
    await openInboundErrorThroughRegistry(operator, {
      classLabel: 'Неаутентифицированное сообщение',
      expectedErrorId: unauthError.id,
    })
    await expect(
      operator.page.getByText('Повторная обработка запрещена', { exact: false }),
    ).toBeVisible()
    await expect(operator.page.getByRole('button', { name: 'Повторить обработку' })).toBeDisabled()
    await operator.page.getByRole('button', { name: 'Отметить решённой' }).click()
    await operator.page
      .getByRole('form', { name: 'Ручное разрешение входящей ошибки' })
      .getByLabel('Причина решения (обязательно)')
      .fill(unauthResolveReason)
    await operator.page.getByRole('button', { name: 'Подтвердить решение' }).click()
    await expect(
      operator.page.getByRole('region', { name: 'Диагностика ошибки' }),
    ).toContainText('Решена', { timeout: 30_000 })

    // Ручной запуск сверки: отличается от release владельца, завершается с
    // курсором и числом прочитанных результатов, попадает в историю запусков.
    // Конфликт с параллельным плановым запуском (409) — повод повторить клик.
    await operator.page.goto(new URL('/reconciliation', MAIN_UI_URL).toString())
    await expect(
      operator.page.getByRole('heading', { level: 1, name: 'Сверка результатов' }),
    ).toBeVisible()
    const runStatus = operator.page.getByRole('status').filter({ hasText: 'Запуск от' })
    for (let attempt = 0; attempt < 4; attempt++) {
      await operator.page.getByRole('button', { name: 'Запустить сверку' }).click()
      const completed = await runStatus
        .waitFor({ state: 'visible', timeout: 20_000 })
        .then(() => true)
        .catch(() => false)
      if (completed) break
      await operator.page.waitForTimeout(2_000)
    }
    await expect(runStatus).toContainText('Завершена')
    await expect(runStatus).toContainText('прочитано результатов:')
    await expect(
      operator.page.getByRole('region', { name: 'Последний запуск сверки' }),
    ).toContainText('Курсор')
    await expect(
      operator.page.getByRole('list', { name: 'Запуски сверки' }).locator('li').first(),
    ).toBeVisible()

    // Внешние журналы read-only: состояние, результаты задания и аудит.
    await operator.page.goto(new URL('/external-service', MAIN_UI_URL).toString())
    await expect(operator.page.getByRole('heading', { level: 1, name: 'Внешний сервис' })).toBeVisible()
    await expect(operator.page.getByRole('region', { name: 'Активный пресет' })).toContainText('NORMAL')
    await expect(
      operator.page.getByRole('region', { name: 'Независимые счётчики' }),
    ).toBeVisible()
    await operator.page.goto(
      new URL(`/external-service/results?businessTaskId=${taskId}`, MAIN_UI_URL).toString(),
    )
    await expect(
      operator.page.getByRole('heading', { level: 1, name: 'Внешние результаты' }),
    ).toBeVisible()
    const externalList = operator.page.getByRole('list', { name: 'Внешние результаты' })
    await expect(externalList).toContainText(receipts[0].resultId)
    await operator.page.goto(new URL('/external-service/audit', MAIN_UI_URL).toString())
    await expect(operator.page.getByRole('heading', { level: 1, name: 'Внешний аудит' })).toBeVisible()

    // Общий отчёт оператора (scope=all) с фильтром по инициатору и CSV.
    await openExecutionReport(operator.page)
    await expect(
      operator.page.getByText('Общий отчёт по всем инициаторам с фильтрами периода и инициатора.'),
    ).toBeVisible()
    await operator.page.getByLabel('Инициатор').fill('initiator')
    await operator.page.getByRole('button', { name: 'Применить', exact: true }).click()
    await waitReportShowsTask(operator, title, taskId)
    const csv = await downloadReportCsv(operator.page)
    expect(csv.content).toContain(`${taskId},${title},initiator,`)

    operator.assertClean('оператор: ошибки, сверка, журналы, отчёт')
  } finally {
    await Promise.all([operator.page.context().close(), disposeAll([initiator.ctx, operatorCtx.ctx])])
  }
})

test('4. Руководитель: dashboard, реестры, история, ошибки, сверка, внешние журналы и отчёт без изменяющих действий', async ({
  browser,
}) => {
  test.setTimeout(300_000)
  const manager = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  const title = `${FRAGMENT} manager-readonly`
  const initiator = await loginMainContext('initiator')
  const managerCtx = await loginMainContext('manager')
  try {
    // Собственные данные прогона: успешное задание и открытая входящая ошибка.
    const task = await createTask(initiator.ctx, title, `${title} — описание`)
    const taskId = task.businessTaskId
    await waitFor(
      'задание получило фактический успех',
      async () => {
        const details = await getJson<{ actualResult: { outcome: string } }>(
          managerCtx.ctx,
          `/api/tasks/${taskId}`,
        )
        return details.actualResult.outcome === 'SUCCESS' ? details : null
      },
      { timeoutMs: 60_000, intervalMs: 1_000 },
    )
    const malformedResultId = randomUUID()
    const malformed = await sendIntegrationCallback({
      resultId: malformedResultId,
      businessTaskId: taskId,
      source: 'EXECUTION',
      occurredAt: new Date().toISOString(),
      sequence: 1,
      payload: { note: `manager read-only ${RUN}` },
    })
    expect(malformed.status).toBe(400)
    const malformedError = await findInboundError(managerCtx.ctx, 'MALFORMED_PAYLOAD', taskId)

    await loginInternal(manager, INTERNAL_USERS.manager)

    // Dashboard: шесть показателей совпадают с GET /api/dashboard (перечитывание
    // до согласованного снимка — фоновые переходы старых заданий допустимы).
    await manager.page.goto(new URL('/dashboard', MAIN_UI_URL).toString())
    await expect(manager.page.getByRole('heading', { level: 1, name: 'Сводная панель' })).toBeVisible()
    await expect(manager.page.locator('li.dashboard-metric')).toHaveCount(6)
    await waitFor(
      'показатели dashboard совпадают с API',
      async () => {
        const api = await getJson<DashboardView>(managerCtx.ctx, '/api/dashboard')
        const expected: Array<[string, number]> = [
          ['Всего заданий', api.totalTasks],
          ['Ожидают', api.pendingTasks],
          ['Требуют действия', api.actionRequiredTasks],
          ['Закрыты оператором', api.manuallyClosedTasks],
          ['Фактически успешны', api.succeededTasks],
          ['Ошибка исполнения', api.executionErrorTasks],
        ]
        for (const [label, value] of expected) {
          const card = manager.page.locator('li.dashboard-metric', { hasText: label })
          if ((await card.locator('.dashboard-metric__value').textContent()) !== String(value)) {
            await manager.page.reload()
            return null
          }
        }
        return true
      },
      { timeoutMs: 45_000, intervalMs: 2_000 },
    )
    await expectNoMutatingControls(manager.page, 'dashboard руководителя')

    // Общий реестр и карточка с историей — только чтение.
    await manager.page.goto(new URL('/tasks', MAIN_UI_URL).toString())
    await expect(manager.page.getByRole('heading', { level: 1, name: 'Реестр заданий' })).toBeVisible()
    await manager.page.getByLabel('Поиск по названию и описанию').fill(title)
    await manager.page.getByRole('button', { name: 'Найти', exact: true }).click()
    await manager.page.getByRole('link', { name: title, exact: true }).click()
    await expect(manager.page.getByRole('heading', { level: 1, name: title })).toBeVisible()
    await expect(manager.page.locator('article.task-card')).toContainText('Инициатор initiator')
    await expect(
      manager.page.getByRole('region', { name: 'Фактический результат' }),
    ).toContainText('Исполнение завершилось успешно')
    const historyRegion = manager.page.getByRole('region', { name: 'История задания' })
    await expect(historyRegion).toContainText('Задание создано')
    await expect(historyRegion).toContainText('Получен результат')
    await expectNoMutatingControls(manager.page, 'карточка задания руководителя')

    // Входящие ошибки — режим чтения без действий оператора.
    await openInboundErrorThroughRegistry(manager, {
      classLabel: 'Повреждённое сообщение',
      expectedErrorId: malformedError.id,
      businessTaskId: taskId,
    })
    await expect(manager.page.getByText('Представление только для чтения')).toBeVisible()
    await expectNoMutatingControls(manager.page, 'входящая ошибка руководителя')

    // Сверка — история запусков без ручного запуска.
    await manager.page.goto(new URL('/reconciliation', MAIN_UI_URL).toString())
    await expect(manager.page.getByRole('heading', { level: 1, name: 'Сверка результатов' })).toBeVisible()
    await expect(
      manager.page.getByRole('region', { name: 'История запусков сверки' }),
    ).toBeVisible()
    await expectNoMutatingControls(manager.page, 'сверка руководителя')

    // Внешние журналы и аудит — реальные данные без управляющих действий.
    await manager.page.goto(new URL('/external-service', MAIN_UI_URL).toString())
    await expect(manager.page.getByRole('region', { name: 'Активный пресет' })).toContainText('NORMAL')
    await expectNoMutatingControls(manager.page, 'состояние внешнего сервиса')
    await manager.page.goto(
      new URL(`/external-service/results?businessTaskId=${taskId}`, MAIN_UI_URL).toString(),
    )
    await expect(manager.page.getByRole('list', { name: 'Внешние результаты' })).toContainText(taskId)
    await expectNoMutatingControls(manager.page, 'внешние результаты руководителя')
    await manager.page.goto(new URL('/external-service/audit', MAIN_UI_URL).toString())
    await expect(manager.page.getByRole('heading', { level: 1, name: 'Внешний аудит' })).toBeVisible()
    await expectNoMutatingControls(manager.page, 'внешний аудит руководителя')

    // Общий отчёт и CSV — доступны руководителю в режиме чтения.
    await openExecutionReport(manager.page)
    await expect(
      manager.page.getByText('Общий отчёт по всем инициаторам с фильтрами периода и инициатора.'),
    ).toBeVisible()
    await waitReportShowsTask(manager, title, taskId)
    const csv = await downloadReportCsv(manager.page)
    expect(csv.content).toContain(`${taskId},${title},initiator,`)
    await expectNoMutatingControls(manager.page, 'отчёт руководителя')

    manager.assertClean('руководитель: read-only обход')
  } finally {
    await Promise.all([manager.page.context().close(), disposeAll([initiator.ctx, managerCtx.ctx])])
  }
})

test('5. Физически остановленный эмулятор: явная ошибка чтения и lastSuccessfulReadAt у оператора и руководителя', async ({
  browser,
}) => {
  test.setTimeout(300_000)
  const ignoreStoppedEmulator = (message: string) =>
    isConsoleHttpStatus(401, 502)(message) || message.includes('net::ERR_')
  const operator = await newTrackedPage(browser, { ignoreConsoleError: ignoreStoppedEmulator })
  const manager = await newTrackedPage(browser, { ignoreConsoleError: ignoreStoppedEmulator })
  const title = `${FRAGMENT} emulator-down`
  const initiator = await loginMainContext('initiator')
  const operatorCtx = await loginMainContext('operator')
  try {
    // Задание с результатом до остановки: журнал не пуст, устаревшие данные
    // не должны подменять ошибку чтения.
    const task = await createTask(initiator.ctx, title, `${title} — описание`)
    const taskId = task.businessTaskId
    await waitForActualOutcome(operatorCtx.ctx, taskId, 'SUCCESS', 60_000)

    await loginInternal(operator, INTERNAL_USERS.operator)
    await loginInternal(manager, INTERNAL_USERS.manager)
    // Успешное чтение до остановки фиксирует lastSuccessfulReadAt в backend.
    for (const tracked of [operator, manager]) {
      await tracked.page.goto(new URL('/external-service', MAIN_UI_URL).toString())
      await expect(
        tracked.page.getByRole('region', { name: 'Независимые счётчики' }),
      ).toBeVisible({ timeout: 30_000 })
    }

    await compose(['stop', 'emulator'])
    await waitHttpGone(`${EMULATOR_URL}/actuator/health`)
    try {
      for (const tracked of [operator, manager]) {
        // Состояние внешнего сервиса: явная ошибка и время последнего успешного
        // чтения вместо устаревших счётчиков.
        await tracked.page.goto(new URL('/external-service', MAIN_UI_URL).toString())
        await expectExternalReadErrorVisible(tracked.page)
        await expect(
          tracked.page.getByRole('region', { name: 'Независимые счётчики' }),
        ).toHaveCount(0)
        // Журнал результатов: та же явная ошибка, а не пустой журнал.
        await tracked.page.goto(
          new URL(`/external-service/results?businessTaskId=${taskId}`, MAIN_UI_URL).toString(),
        )
        await expectExternalReadErrorVisible(tracked.page)
        await expect(tracked.page.getByText('Результатов пока нет')).toHaveCount(0)
        // Внешний аудит: ошибка чтения не подменяется пустым журналом.
        await tracked.page.goto(new URL('/external-service/audit', MAIN_UI_URL).toString())
        await expectExternalReadErrorVisible(tracked.page)
        await expect(tracked.page.getByText('Записей аудита пока нет')).toHaveCount(0)
      }
    } finally {
      // Эмулятор восстанавливается в finally независимо от исхода проверок.
      await ensureServicesUp(ALL_SERVICES)
    }

    // После восстановления обе роли снова читают реальные данные эмулятора.
    for (const tracked of [operator, manager]) {
      await tracked.page.goto(new URL('/external-service', MAIN_UI_URL).toString())
      await expect(
        tracked.page.getByRole('region', { name: 'Независимые счётчики' }),
      ).toBeVisible({ timeout: 60_000 })
    }

    operator.assertClean('оператор: недоступность эмулятора')
    manager.assertClean('руководитель: недоступность эмулятора')
  } finally {
    await Promise.all([
      operator.page.context().close(),
      manager.page.context().close(),
      disposeAll([initiator.ctx, operatorCtx.ctx]),
    ])
  }
})

test('6. Владелец: исправленный результат, доставка в выбранном порядке и внешний аудит', async ({
  browser,
}) => {
  test.setTimeout(300_000)
  const owner = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  const operator = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  const title = `${FRAGMENT} owner-corrected`
  const correctedMessage = `Исправленный результат владельца с более ранним occurredAt (${RUN})`
  const initiator = await loginMainContext('initiator')
  const operatorCtx = await loginMainContext('operator')
  const ownerCtx = await loginOwnerContext()
  try {
    await loginOwner(owner)
    await selectPresetThroughConsoleUi(owner, 'MANUAL_RESULT_DELIVERY')
    await loginInternal(operator, INTERNAL_USERS.operator)

    const task = await createTask(initiator.ctx, title, `${title} — описание`)
    const taskId = task.businessTaskId
    // Результат сохранён эмулятором и ожидает ручной доставки (PENDING).
    const original = await waitFor<EmulatorResultEntry>(
      'эмулятор сохранил результат, ожидающий ручной доставки',
      async () => {
        const results = await listEmulatorResults(ownerCtx, taskId)
        return results.find((entry) => entry.delivery.status === 'PENDING') ?? null
      },
      { timeoutMs: 60_000, intervalMs: 1_000 },
    )
    const originalId = original.resultId

    // Владелец отмечает исходный результат, затем создаёт исправленный с
    // более ранним occurredAt — прежние записи и счётчик исполнений не меняются.
    await openConsoleResultsFiltered(owner, taskId)
    await waitConsoleResultRow(owner, originalId)
    await selectConsoleResultForRelease(owner, originalId)
    const correctedId = await createCorrectedResultThroughConsole(owner, taskId, {
      outcome: 'FAILURE',
      errorMessage: correctedMessage,
      occurredAtUtc: new Date(new Date(original.occurredAt).getTime() - 5 * 60_000),
    })
    expect(correctedId, 'исправленный результат — новый resultId').not.toBe(originalId)
    await owner.page.getByRole('button', { name: 'Добавить resultId в очередь ручной доставки' }).click()

    // Выбранный порядок: исправленный первым, исходный вторым (вопреки порядку
    // sequence); команда доставляет строго в нём.
    await owner.page.getByRole('button', { name: 'Переместить выше позицию 2' }).click()
    await confirmReleaseThroughConsole(owner, [correctedId, originalId])

    // Основное приложение получило callback-доставки строго в порядке команды.
    // Плановая сверка может законно добавлять записи-дубли; дожидаемся
    // прохождения курсора по всем результатам, после чего итоговое состояние
    // детерминировано.
    await waitFor(
      'callback-доставки обоих результатов зафиксированы',
      async () => {
        const results = await listOperatorResults(operatorCtx.ctx, taskId)
        const callbacks = results.filter((entry) => entry.channel === 'CALLBACK')
        return callbacks.length >= 2 ? results : null
      },
      { timeoutMs: 60_000, intervalMs: 1_000 },
    )
    await settleReconciliation(operatorCtx.ctx)
    const received = await listOperatorResults(operatorCtx.ctx, taskId)
    const callbackOrder = received
      .filter((entry) => entry.channel === 'CALLBACK')
      .map((entry) => entry.resultId)
    expect(callbackOrder.slice(0, 2), 'порядок callback-доставок совпадает с командой').toEqual([
      correctedId,
      originalId,
    ])
    // Актуальным является последнее полученное сообщение — независимо от
    // occurredAt исправленного результата.
    const lastReceived = received[received.length - 1]
    const operatorTask = await waitForActualOutcome(
      operatorCtx.ctx,
      taskId,
      lastReceived.outcome,
      30_000,
    )
    expect(operatorTask.actualOutcome).toBe(lastReceived.outcome)

    // Бизнес-исполнение осталось единственным: исправленный результат — новое
    // внешнее сообщение, а не повторное исполнение.
    const externalTask = await getJson<{ executionsTotal: number }>(
      ownerCtx,
      `/management/api/tasks/${taskId}`,
    )
    expect(externalTask.executionsTotal, 'счётчик исполнений не изменился').toBe(1)

    // Оператор видит обе записи в хронологии получения с идентификаторами.
    await openOperatorCard(operator, taskId, title)
    const resultsRegion = operator.page.getByRole('region', { name: 'Хронология результатов' })
    await expect(resultsRegion).toContainText(`result_id: ${correctedId}`, { timeout: 30_000 })
    await expect(resultsRegion).toContainText(`result_id: ${originalId}`)
    await expect(resultsRegion).toContainText('Актуальный результат')

    // Внешний аудит консоли: создание и доставка с автором, временем и ссылками.
    await owner.page.goto(new URL('/audit?action=CORRECTED_RESULT_CREATED', CONSOLE_URL).toString())
    await expect(
      owner.page.getByRole('heading', { level: 1, name: 'Внешний аудит действий' }),
    ).toBeVisible()
    const createdRow = owner.page.locator('tbody tr').first()
    await expect(createdRow).toContainText('Создан исправленный результат')
    await expect(createdRow).toContainText('owner')
    await expect(createdRow.locator('code', { hasText: correctedId })).toBeVisible()
    // Ссылка результата открывает журнал с подсветкой записи.
    await createdRow.getByRole('link', { name: correctedId }).click()
    await expect(owner.page.getByText('подсвечены в журнале')).toBeVisible({ timeout: 30_000 })
    await expect(owner.page.locator('tr.data-table__row--highlighted')).toContainText(correctedId)

    await owner.page.goto(new URL('/audit?action=RESULTS_RELEASED', CONSOLE_URL).toString())
    const releasedRow = owner.page.locator('tbody tr').first()
    await expect(releasedRow).toContainText('Ручная доставка результатов')
    await expect(releasedRow).toContainText('owner')
    const releasedLinks = releasedRow.locator('.audit-result-links li')
    await expect(releasedLinks).toHaveCount(2)
    await expect(releasedLinks.nth(0)).toContainText(correctedId)
    await expect(releasedLinks.nth(1)).toContainText(originalId)

    await owner.page.goto(new URL('/audit?action=SCENARIO_CHANGED', CONSOLE_URL).toString())
    const scenarioRow = owner.page.locator('tbody tr').first()
    await expect(scenarioRow).toContainText('Смена пресета')
    await expect(scenarioRow).toContainText('MANUAL_RESULT_DELIVERY')
    await expect(scenarioRow).toContainText('owner')

    // Тот же аудит доступен оператору через read-only прокси основного backend.
    const releasedAudit = await listExternalAudit(operatorCtx.ctx, 'RESULTS_RELEASED')
    expect(releasedAudit.content[0].resultIds).toEqual([correctedId, originalId])
    expect(releasedAudit.content[0].actor).toBe('owner')
    const createdAudit = await listExternalAudit(operatorCtx.ctx, 'CORRECTED_RESULT_CREATED')
    expect(createdAudit.content[0].resultIds).toContain(correctedId)

    owner.assertClean('владелец: исправленный результат и аудит')
    operator.assertClean('оператор: хронология результатов')
  } finally {
    await Promise.all([
      owner.page.context().close(),
      operator.page.context().close(),
      disposeAll([initiator.ctx, operatorCtx.ctx, ownerCtx]),
    ])
  }
})

test('7. Оператор и руководитель сопоставляют внешние result/audit ID с внутренней историей', async ({
  browser,
}) => {
  test.setTimeout(300_000)
  const operator = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  const manager = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  const title = `${FRAGMENT} id-matching`
  const initiator = await loginMainContext('initiator')
  const operatorCtx = await loginMainContext('operator')
  const managerCtx = await loginMainContext('manager')
  try {
    const task = await createTask(initiator.ctx, title, `${title} — описание`)
    const taskId = task.businessTaskId
    await waitForActualOutcome(operatorCtx.ctx, taskId, 'SUCCESS', 60_000)

    // Внутренняя история обеими ролями: оператор читает журнал результатов,
    // руководитель — историю задания; идентификаторы совпадают.
    const internal = await listOperatorResults(operatorCtx.ctx, taskId)
    expect(internal.length).toBeGreaterThanOrEqual(1)
    const resultId = internal[0].resultId
    const operationId = internal[0].operationId
    expect(operationId, 'операция доставки известна внутренней истории').toBeTruthy()
    expect(internal.every((entry) => entry.resultId === resultId)).toBe(true)
    const history = await getTaskHistory(managerCtx.ctx, taskId)
    const receivedEntry = history.content.find((entry) => entry.type === 'RESULT_RECEIVED')
    expect(receivedEntry?.resultId, 'история задания ссылается на тот же resultId').toBe(resultId)

    // Внешние журналы через read-only прокси возвращают те же идентификаторы.
    const externalResults = await waitFor(
      'внешний журнал отражает доставленный результат',
      async () => {
        const page = await listExternalResults(operatorCtx.ctx, taskId)
        const entry = page.content.find((item) => item.resultId === resultId)
        return entry && entry.delivery.status === 'DELIVERED' ? page : null
      },
      { timeoutMs: 30_000, intervalMs: 1_000 },
    )
    expect(externalResults.content).toHaveLength(1)
    expect(externalResults.content[0].operationId).toBe(operationId)
    const deliveredAudit = await waitFor(
      'запись внешнего аудита об автоматической доставке',
      async () => {
        const page = await listExternalAudit(operatorCtx.ctx, 'RESULT_DELIVERED')
        return page.content.find((entry) => (entry.resultIds ?? []).includes(resultId)) ?? null
      },
      { timeoutMs: 30_000, intervalMs: 1_000 },
    )
    expect(deliveredAudit.actor).toBe('SYSTEM')
    expect(deliveredAudit.actorKind).toBe('SYSTEM')

    // UI оператора: внутренняя хронология ↔ внешние журналы и аудит.
    await loginInternal(operator, INTERNAL_USERS.operator)
    await openOperatorCard(operator, taskId, title)
    const resultsRegion = operator.page.getByRole('region', { name: 'Хронология результатов' })
    await expect(resultsRegion).toContainText(`result_id: ${resultId}`)
    await expect(resultsRegion).toContainText(`operation_id доставки: ${operationId}`)
    await operator.page.goto(
      new URL(`/external-service/results?businessTaskId=${taskId}`, MAIN_UI_URL).toString(),
    )
    const externalList = operator.page.getByRole('list', { name: 'Внешние результаты' })
    await expect(externalList).toContainText(resultId)
    await expect(externalList).toContainText(operationId!)
    await operator.page.goto(
      new URL('/external-service/audit?action=RESULT_DELIVERED', MAIN_UI_URL).toString(),
    )
    const auditList = operator.page.getByRole('list', { name: 'Внешний аудит' })
    await expect(auditList).toContainText(resultId)
    await expect(auditList).toContainText(`Запись аудита: ${deliveredAudit.auditId}`)

    // UI руководителя: те же сопоставления в режиме чтения.
    await loginInternal(manager, INTERNAL_USERS.manager)
    await manager.page.goto(new URL(`/tasks/${taskId}`, MAIN_UI_URL).toString())
    await expect(manager.page.getByRole('region', { name: 'История задания' })).toContainText(
      'Получен результат',
    )
    await manager.page.goto(
      new URL(`/external-service/results?businessTaskId=${taskId}`, MAIN_UI_URL).toString(),
    )
    await expect(manager.page.getByRole('list', { name: 'Внешние результаты' })).toContainText(
      resultId,
    )
    await manager.page.goto(
      new URL('/external-service/audit?action=RESULT_DELIVERED', MAIN_UI_URL).toString(),
    )
    await expect(manager.page.getByRole('list', { name: 'Внешний аудит' })).toContainText(resultId)
    await expectNoMutatingControls(manager.page, 'сопоставление идентификаторов руководителем')

    operator.assertClean('оператор: сопоставление идентификаторов')
    manager.assertClean('руководитель: сопоставление идентификаторов')
  } finally {
    await Promise.all([
      operator.page.context().close(),
      manager.page.context().close(),
      disposeAll([initiator.ctx, operatorCtx.ctx, managerCtx.ctx]),
    ])
  }
})
