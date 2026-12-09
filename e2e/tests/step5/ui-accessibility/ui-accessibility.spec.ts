import { randomUUID } from 'node:crypto'
import { expect, test } from '@playwright/test'
import {
  disposeAll,
  loginMainContext,
  loginOwnerContext,
} from '../../support/api'
import {
  INTERNAL_USERS,
  MAIN_UI_URL,
  OWNER_USER,
  isConsoleHttpStatus,
  loginInternal,
} from '../../support/browser'
import { ALL_SERVICES, containerStartedAt, ensureServicesUp } from '../../support/compose'
import {
  createTask,
  getOperatorTask,
  listEmulatorResults,
  listOperatorOperations,
  setScenario,
  waitFor,
  type EmulatorResultEntry,
} from '../../support/delivery'
import {
  confirmReleaseThroughConsole,
  createCorrectedResultThroughConsole,
  downloadReportCsv,
  expectNoMutatingControls,
  getTaskHistory,
  openConsoleResultsFiltered,
  openExecutionReport,
  openInitiatorCard,
  openOperatorCard,
  selectConsoleResultForRelease,
  selectPresetThroughConsoleUi,
  waitConsoleResultRow,
  waitReportShowsTask,
} from '../../full-journey/support/journey'
import {
  activateByKeyboard,
  createTaskByKeyboard,
  expectManagementApiDeniedForInternalSession,
  expectNoHorizontalOverflow,
  loginInternalByKeyboard,
  loginOwnerByKeyboard,
  newMinWidthPage,
  selectPresetByKeyboard,
} from './support/accessibility'

/**
 * WP-05-03 (П17): полный UI-путь и доступность взаимодействий. Один сквозной
 * Playwright-сценарий всех девяти шагов П17 на живом изолированном Docker
 * Compose (project secreate-s5-c): инициатор создаёт и наблюдает результат,
 * владелец выбирает LOST_RESPONSE_AFTER_EXECUTION, оператор видит ошибку и
 * выполняет ручной retry без доступа к управляющему API, владелец выбирает
 * MANUAL_RESULT_DELIVERY и вручную доставляет сохранённый результат, владелец
 * создаёт и доставляет исправленный результат (основной UI получает его в
 * истории), проверяются загрузка/пустой список/ошибка/требуемое действие,
 * данные обновляются коротким опросом без SQL и пересоздания сервисов, а
 * руководитель сопоставляет внешние журналы/аудит с внутренней историей и
 * формирует отчёт. Оба UI проверяются на минимальной ширине 1280×800 px и при
 * управлении формами с клавиатуры (Tab/Shift+Tab/Enter/стрелки radio group).
 *
 * Правила пакета: никакого SQL (всё состояние создаётся и проверяется через
 * реальные HTTP API и UI), никакого пересоздания сервисов (факт неизменности
 * StartedAt контейнеров проверяется явно), уникальные UUID/названия на запуск —
 * повторный прогон не требует ручной очистки. Глобальный пресет после теста
 * возвращается в NORMAL. Существующие проверки не дублируются: сценарий
 * связывает ранее доказанные фрагменты (создание, retry, release, исправленный
 * результат, отчёт) в единый сквозной путь П17 и добавляет отсутствующие
 * связи — минимальную ширину, клавиатурное управление и явный polling.
 */

const RUN = randomUUID().slice(0, 8)
const FRAGMENT = `E2E-WP0503-${RUN}`

test.beforeAll(async () => {
  await ensureServicesUp(ALL_SERVICES)
})

test.afterEach(async () => {
  // Восстановление окружения после любого исхода: сервисы подняты, пресет NORMAL.
  await ensureServicesUp(ALL_SERVICES)
  const owner = await loginOwnerContext()
  try {
    await setScenario(owner, 'NORMAL')
  } finally {
    await disposeAll([owner])
  }
})

test('П17: полный UI-путь четырёх ролей на 1280×800 px с клавиатурным управлением формами', async ({
  browser,
}) => {
  test.setTimeout(480_000)
  // 404 — от осознанного открытия несуществующего задания (шаг 6, состояние ошибки).
  const initiator = await newMinWidthPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401, 404) })
  const owner = await newMinWidthPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  const operator = await newMinWidthPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401, 409) })
  const manager = await newMinWidthPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  const initiatorCtx = await loginMainContext('initiator')
  const operatorCtx = await loginMainContext('operator')
  const managerCtx = await loginMainContext('manager')
  const ownerCtx = await loginOwnerContext()
  // Граница для проверки отсутствия пересоздания сервисов (шаг 7).
  const backendStartedAt = await containerStartedAt('backend')
  const emulatorStartedAt = await containerStartedAt('emulator')
  const titleA = `${FRAGMENT} keyboard-create`
  const titleB = `${FRAGMENT} lost-response`
  const titleC = `${FRAGMENT} manual-delivery`
  const titleD = `${FRAGMENT} action-required`
  const correctedMarker = `corrected-${RUN}`
  try {
    // =====================================================================
    // Шаг 1 (+9): инициатор входит и создаёт задание с клавиатуры, наблюдает
    // статус и содержимое результата. Основной SPA на 1280×800 px.
    // =====================================================================
    await loginInternalByKeyboard(initiator, INTERNAL_USERS.initiator)
    await expectNoHorizontalOverflow(initiator.page, 'реестр инициатора после входа с клавиатуры')

    const taskAId = await createTaskByKeyboard(initiator, titleA, `${titleA} — описание`)
    await openInitiatorCard(initiator, taskAId)
    const acceptanceA = initiator.page.getByRole('region', { name: 'Приём задания' })
    const actualA = initiator.page.getByRole('region', { name: 'Фактический результат' })
    await expect(acceptanceA).toContainText('Приём подтверждён', { timeout: 60_000 })
    await expect(actualA).toContainText('Исполнение завершилось успешно', { timeout: 60_000 })
    await expect(actualA.locator('pre')).toBeVisible()
    await expect(initiator.page.locator('.task-status--done')).toHaveText('Выполнено')
    await expectNoHorizontalOverflow(initiator.page, 'карточка задания инициатора на 1280 px')

    // =====================================================================
    // Шаг 2 (+9): владелец входит в независимую консоль и выбирает
    // LOST_RESPONSE_AFTER_EXECUTION строго с клавиатуры. Консоль на 1280×800 px.
    // =====================================================================
    await loginOwnerByKeyboard(owner, OWNER_USER.login, OWNER_USER.password)
    await expectNoHorizontalOverflow(owner.page, 'сводная панель консоли после входа с клавиатуры')
    await selectPresetByKeyboard(owner, 'LOST_RESPONSE_AFTER_EXECUTION')

    // =====================================================================
    // Шаг 3: оператор видит ошибку потерянного ответа и выполняет ручной retry
    // через UI без доступа к управляющему API эмулятора.
    // =====================================================================
    await loginInternal(operator, INTERNAL_USERS.operator)
    // Прямой вызов управляющего API эмулятора с сессией оператора отклоняется.
    await expectManagementApiDeniedForInternalSession(operatorCtx.token)

    // Оператор уже в системе; инициатор создаёт задание под активным пресетом.
    // Создание через реальный API инициатора, чтобы ручной retry оператора
    // гарантированно попал в окно потерянного ответа (приём ещё не подтверждён).
    const taskB = await createTask(initiatorCtx.ctx, titleB, `${titleB} — описание`)
    const taskBId = taskB.businessTaskId
    await openOperatorCard(operator, taskBId, titleB)
    // Симптом потерянного ответа: задание не подтверждает приём, retry доступен.
    const exchangeB = operator.page.getByRole('region', { name: 'Состояние обмена' })
    await expect(exchangeB).toBeVisible()
    const retryButton = operator.page.getByRole('button', { name: 'Повторить', exact: true })
    await expect(retryButton, 'ручной retry доступен оператору при потерянном ответе').toBeEnabled()
    // Ручной retry строго с клавиатуры: Tab до кнопки, Space активирует её
    // (семантика обычной кнопки type="button"). Принятие ручного действия
    // оператора фиксируется ответом POST /retry: 200 означает, что действие
    // принято и новая операция доставки отправлена (повтор с тем же ключом
    // здесь невозможен — ключ свежий на каждый клик).
    const retryResponsePromise = operator.page.waitForResponse(
      (response) =>
        response.url().includes(`/api/operator/tasks/${taskBId}/retry`) &&
        response.request().method() === 'POST',
      { timeout: 30_000 },
    )
    await activateByKeyboard(operator.page, retryButton, 'Space', 40)
    const retryResponse = await retryResponsePromise
    expect(retryResponse.status(), 'ручной retry оператора принят (HTTP 200)').toBe(200)

    // Журнал операций показывает ошибку потерянного ответа и операцию retry.
    const operationsRegion = operator.page.getByRole('region', { name: 'Операции доставки' })
    await expect(operationsRegion).toContainText('Временная ошибка', { timeout: 60_000 })
    const operationsB = await waitFor(
      'операция доставки записана в журнал после ручного retry',
      async () => {
        const operations = await listOperatorOperations(operatorCtx.ctx, taskBId)
        return operations.length >= 1 ? operations : null
      },
      { timeoutMs: 90_000, intervalMs: 1_000 },
    )
    expect(
      new Set(operationsB.map((operation) => operation.operationId)).size,
      'каждая операция доставки имеет уникальный operation_id',
    ).toBe(operationsB.length)
    expect(
      operationsB.some((operation) => operation.outcome === 'TEMPORARY_ERROR'),
      'оператор видит временную ошибку потерянного ответа',
    ).toBe(true)
    // Итоговое состояние задания детерминировано: результат восстановлен сверкой.
    await waitFor(
      'задание с потерянным ответом получило фактический успех',
      async () => {
        const task = await getOperatorTask(operatorCtx.ctx, taskBId)
        return task.actualOutcome === 'SUCCESS' ? task : null
      },
      { timeoutMs: 90_000, intervalMs: 1_000 },
    )

    // =====================================================================
    // Шаг 4: владелец выбирает MANUAL_RESULT_DELIVERY и вручную доставляет
    // сохранённый результат следующей операции (задание C).
    // =====================================================================
    await selectPresetThroughConsoleUi(owner, 'MANUAL_RESULT_DELIVERY')
    const taskC = await createTask(initiatorCtx.ctx, titleC, `${titleC} — описание`)
    const taskCId = taskC.businessTaskId

    // Карточка инициатора открыта заранее: результат появится коротким опросом.
    let taskCDetailsReads = 0
    initiator.page.on('response', (response) => {
      const url = new URL(response.url())
      if (url.pathname === `/api/tasks/${taskCId}` && response.request().method() === 'GET') {
        taskCDetailsReads += 1
      }
    })
    await openInitiatorCard(initiator, taskCId)
    const actualC = initiator.page.getByRole('region', { name: 'Фактический результат' })

    // Владелец дожидается сохранённого результата и вручную доставляет его.
    const pendingC = await waitFor<EmulatorResultEntry>(
      'эмулятор сохранил результат задания C, ожидающий ручной доставки',
      async () => {
        const results = await listEmulatorResults(ownerCtx, taskCId)
        return results.find((entry) => entry.delivery.status === 'PENDING') ?? null
      },
      { timeoutMs: 60_000, intervalMs: 1_000 },
    )
    const originalCId = pendingC.resultId
    await openConsoleResultsFiltered(owner, taskCId)
    await waitConsoleResultRow(owner, originalCId)
    await selectConsoleResultForRelease(owner, originalCId)
    await confirmReleaseThroughConsole(owner, [originalCId])

    // Основной UI получает результат без перезагрузки страницы (короткий опрос).
    await expect(actualC).toContainText('Исполнение завершилось успешно', { timeout: 60_000 })

    // =====================================================================
    // Шаг 5 (+7): владелец создаёт исправленный результат и доставляет его;
    // основной UI получает его в истории коротким опросом без SQL и без
    // пересоздания сервисов.
    // =====================================================================
    const readsBeforeCorrected = taskCDetailsReads
    await openConsoleResultsFiltered(owner, taskCId)
    const correctedCId = await createCorrectedResultThroughConsole(owner, taskCId, {
      outcome: 'SUCCESS',
      payload: { corrected: true, marker: correctedMarker },
      occurredAtUtc: new Date(),
    })
    expect(correctedCId, 'исправленный результат — новый resultId').not.toBe(originalCId)
    await waitConsoleResultRow(owner, correctedCId)
    await selectConsoleResultForRelease(owner, correctedCId)
    await confirmReleaseThroughConsole(owner, [correctedCId])

    // Исправленный результат появляется в открытой карточке без перезагрузки.
    await expect(actualC).toContainText(correctedMarker, { timeout: 60_000 })
    await expect(
      initiator.page.getByRole('region', { name: 'История задания' }),
    ).toContainText('Получен результат', { timeout: 60_000 })
    // Явное доказательство короткого опроса: карточка перечитывала задание.
    expect(
      taskCDetailsReads,
      'данные обновились коротким опросом (GET карточки без перезагрузки)',
    ).toBeGreaterThan(readsBeforeCorrected)
    // Сервисы не пересоздавались и не перезапускались в ходе сценария.
    expect(await containerStartedAt('backend'), 'backend не пересоздавался').toBe(backendStartedAt)
    expect(await containerStartedAt('emulator'), 'эмулятор не пересоздавался').toBe(emulatorStartedAt)

    // =====================================================================
    // Шаг 6: понятные сообщения при загрузке, пустом списке, ошибке и
    // требуемом действии.
    // =====================================================================
    // Загрузка: реальный ответ карточки задержан на уровне браузера — виден
    // явный индикатор загрузки, а не пустая или устаревшая карточка.
    await initiator.page.route(`**/api/tasks/${taskCId}`, async (route) => {
      await new Promise((resolve) => setTimeout(resolve, 1_500))
      await route.continue()
    })
    await initiator.page.reload()
    await expect(
      initiator.page.getByRole('status').filter({ hasText: 'Загрузка задания…' }),
    ).toBeVisible()
    await expect(initiator.page.locator('article.task-card')).toBeVisible({ timeout: 30_000 })
    await initiator.page.unroute(`**/api/tasks/${taskCId}`)

    // Пустой список: поиск по собственному реестру без совпадений.
    await initiator.page.goto(new URL('/tasks', MAIN_UI_URL).toString())
    await initiator.page.getByLabel('Поиск по названию и описанию').fill(`${FRAGMENT} отсутствует`)
    await initiator.page.getByRole('button', { name: 'Найти', exact: true }).click()
    await expect(initiator.page.getByText('Заданий не найдено')).toBeVisible()

    // Ошибка: карточка несуществующего задания показывает явную ошибку чтения.
    await initiator.page.goto(
      new URL(`/tasks/${randomUUID()}`, MAIN_UI_URL).toString(),
    )
    const notFoundAlert = initiator.page.getByRole('alert').filter({ hasText: 'Задание не найдено' })
    await expect(notFoundAlert).toBeVisible()
    await expect(notFoundAlert).toContainText('Не удалось загрузить данные')

    // Требуемое действие: постоянный отказ содержимого требует исправленной копии.
    await selectPresetThroughConsoleUi(owner, 'PERMANENT_CONTENT_REJECTION')
    const taskD = await createTask(initiatorCtx.ctx, titleD, `${titleD} — описание`)
    await openInitiatorCard(initiator, taskD.businessTaskId)
    await expect(
      initiator.page.getByRole('region', { name: 'Требуемое действие' }),
    ).toContainText('Требуется исправленная копия', { timeout: 30_000 })
    await expect(initiator.page.locator('.task-status--action')).toHaveText('Требуется моё действие')
    await selectPresetThroughConsoleUi(owner, 'NORMAL')

    // =====================================================================
    // Шаг 8: руководитель сопоставляет внешние журналы и аудит с внутренней
    // историей и формирует отчёт через UI (read-only).
    // =====================================================================
    await loginInternal(manager, INTERNAL_USERS.manager)
    // Внутренняя история задания C ссылается на оба результата.
    const historyC = await getTaskHistory(managerCtx.ctx, taskCId)
    const internalResultIds = new Set(
      historyC.content.map((entry) => entry.resultId).filter((id): id is string => Boolean(id)),
    )
    expect(internalResultIds.has(originalCId), 'внутренняя история содержит исходный результат').toBe(true)
    expect(internalResultIds.has(correctedCId), 'внутренняя история содержит исправленный результат').toBe(true)

    await manager.page.goto(
      new URL(`/tasks/${taskCId}`, MAIN_UI_URL).toString(),
    )
    await expect(manager.page.getByRole('region', { name: 'История задания' })).toContainText(
      'Получен результат',
    )
    // Внешние журналы показывают те же resultId, что и внутренняя история.
    await manager.page.goto(
      new URL(`/external-service/results?businessTaskId=${taskCId}`, MAIN_UI_URL).toString(),
    )
    const externalList = manager.page.getByRole('list', { name: 'Внешние результаты' })
    for (const resultId of internalResultIds) {
      await expect(externalList, `внешний журнал содержит resultId ${resultId}`).toContainText(resultId)
    }
    // Внешний аудит фиксирует ручную доставку и создание исправленного результата.
    await manager.page.goto(
      new URL('/external-service/audit?action=RESULTS_RELEASED', MAIN_UI_URL).toString(),
    )
    await expect(manager.page.getByRole('list', { name: 'Внешний аудит' })).toContainText(correctedCId)
    await expectNoMutatingControls(manager.page, 'внешний аудит руководителя')

    // Отчёт фактического успеха формируется через UI и выгружается в CSV.
    await openExecutionReport(manager.page)
    await waitReportShowsTask(manager, titleC, taskCId)
    const csv = await downloadReportCsv(manager.page)
    expect(csv.filename).toBe('executions-report.csv')
    expect(csv.content).toContain(`${taskCId},${titleC},initiator,`)
    await expectNoMutatingControls(manager.page, 'отчёт руководителя')

    initiator.assertClean('инициатор: создание, polling, состояния')
    owner.assertClean('владелец: пресеты, release, исправленный результат')
    operator.assertClean('оператор: ошибка и ручной retry')
    manager.assertClean('руководитель: сопоставление и отчёт')
  } finally {
    await Promise.all([
      initiator.page.context().close(),
      owner.page.context().close(),
      operator.page.context().close(),
      manager.page.context().close(),
      disposeAll([initiatorCtx.ctx, operatorCtx.ctx, managerCtx.ctx, ownerCtx]),
    ])
  }
})
