import { randomUUID } from 'node:crypto'
import { expect, test } from '@playwright/test'
import {
  disposeAll,
  expectApiError,
  loginMainContext,
  loginOwnerContext,
  SERVICE_TOKEN,
} from '../../support/api'
import {
  installHistoryInsertBlockTrigger,
  queryCount,
  removeHistoryInsertBlockTrigger,
} from '../../support/db'
import { ALL_SERVICES, ensureServicesUp } from '../../support/compose'
import {
  createTask,
  getEmulatorResultDelivery,
  getFindingsForTask,
  getOperatorTask,
  getReceivedResults,
  getReconciliationCursor,
  getReconciliationRun,
  listEmulatorResults,
  setScenario,
  waitFor,
  waitForActualOutcome,
  type EmulatorResultDelivery,
  type ReconciliationRunView,
} from '../../support/delivery'
import {
  INTERNAL_USERS,
  isConsoleHttpStatus,
  loginInternal,
  newTrackedPage,
  type TrackedPage,
} from '../../support/browser'
import {
  callbackMessage,
  countInboundActionKeys,
  countInboundAttempts,
  countReceivedResultsByResultId,
  findInboundError,
  getInboundError,
  getInboundErrorRow,
  isActualResult,
  listInboundErrors,
  postCallback,
  postRawCallback,
  reprocessInboundError,
  resolveInboundError,
  type InboundErrorDetails,
} from '../../security/support/security'
import {
  createTaskAheadOfReconciliation,
  expectHistoryShowsDiscrepancy,
  findReconciliationRun,
  newestInboundErrorId,
  openReconciliationPage,
  runManualReconciliationRetry,
  runReconciliationThroughUi,
} from './support/errors-reconciliation'

/**
 * WP-05-06 (шаг 5, волна 5A): объединённый сценарий П09 и П13
 * (docs/spec/06-acceptance-tests.md) на итоговом объединённом состоянии
 * против реальных сервисов и PostgreSQL выделенного Compose-контура
 * (project secreate-s5-f, порты 56080/56081/56000/56432/56433, результаты
 * e2e/test-results/step5/wp05-06).
 *
 * Тест 1 — П09 целиком одним непрерывным потоком оператора и руководителя:
 * повреждённое, неаутентифицированное и сообщение с неизвестным заданием;
 * sanitized payload без секретов; неизменное бизнес-состояние; запрет
 * reprocess для UNAUTHENTICATED; read-only руководитель; разрешение с
 * причиной; reprocess допустимого сообщения с новым ключом и автоматическое
 * закрытие; восстановление обработки новым корректным сообщением без SQL.
 * Изолированные микропроверки каждого класса (нормализация причин, конфликты
 * ключей, варианты повреждений) доказаны в WP-04-15
 * (security/inbound-errors.spec.ts, тесты 1–7) и здесь не дублируются.
 *
 * Тест 2 — П13 целиком: MANUAL_RESULT_DELIVERY без callback; детерминированное
 * «результата в основном приложении нет» (синхронизация с плановой сверкой);
 * восстановление автоматической и отдельно ручной сверкой; курсор сохраняется
 * и не откатывается; повторная сверка без неконтролируемых эффектов; finding
 * MISSING_INBOUND_RESULT показан оператору в UI и его разрешение видно
 * (повторный запуск без расхождений). Автоматическая/ручная сверка на уровне
 * API/БД доказана в WP-03-14 (delivery-resilience.spec.ts, тест 9); здесь
 * добавлены недостающие сквозные связи: детерминированное отсутствие
 * результата, UI-отображение расхождения и его разрешения (П13.6) и связь
 * П09×П13 — повреждённое сообщение по восстановленному сверкой заданию.
 *
 * Правила пакета: бизнес-состояние меняется только через реальные API/UI;
 * SQL — только SELECT для независимой верификации. Временная fault-injection —
 * существующий helper блокировки вставки истории (WP-02-12) с гарантированным
 * снятием в finally и afterEach. Пресет эмулятора восстанавливается в NORMAL
 * после каждого теста. Повторный запуск не требует ручной очистки: все
 * идентификаторы, маркеры и ключи уникальны на прогон.
 */

const RUN = randomUUID().slice(0, 8)
const FRAGMENT = `E2E-WP0506-${RUN}`

test.beforeAll(async () => {
  await ensureServicesUp(ALL_SERVICES)
  // Очистка возможных остатков прерванного прогона — до любых проверок.
  await removeHistoryInsertBlockTrigger()
  const owner = await loginOwnerContext()
  try {
    await setScenario(owner, 'NORMAL')
  } finally {
    await owner.dispose()
  }
})

test.afterEach(async () => {
  // Восстановление среды после любого исхода: триггер снят, пресет NORMAL.
  await removeHistoryInsertBlockTrigger()
  const owner = await loginOwnerContext().catch(() => null)
  if (owner) {
    await setScenario(owner, 'NORMAL').catch(() => undefined)
    await owner.dispose()
  }
})

test.afterAll(async () => {
  await removeHistoryInsertBlockTrigger()
})

// ---------------------------------------------------------------------------
// Тест 1. П09: диагностика входящих ошибок и восстановление обработки
// ---------------------------------------------------------------------------

test('1. П09: повреждённое, неаутентифицированное и неизвестное сообщения — диагностика, reprocess/resolve, read-only руководитель, восстановление без SQL', async () => {
  test.setTimeout(300_000)
  const operator = await loginMainContext('operator')
  const manager = await loginMainContext('manager')
  const initiator = await loginMainContext('initiator')
  try {
    // Реальное задание с фактическим успехом — базовое состояние, которое не
    // должно измениться ни от одного ошибочного сообщения (П09.3).
    const task = await createTask(
      initiator.ctx,
      `${FRAGMENT} p09-target`,
      'цель повреждённых, неаутентифицированных и неизвестных callback-сообщений',
    )
    const taskId = task.businessTaskId
    await waitForActualOutcome(operator.ctx, taskId, 'SUCCESS', 60_000)
    // Детерминизм указателя актуальности: ждём, пока плановая сверка пройдёт
    // первичный результат задания. После этого дубли первичного результата
    // исключены и не смогут сместить актуальность с результатов reprocess/
    // корректного сообщения (актуально последнее полученное сообщение).
    const originalResult = await getEmulatorResultDelivery(taskId)
    expect(originalResult, 'первичный результат задания сохранён эмулятором').not.toBeNull()
    await waitFor(
      'курсор сверки прошёл первичный результат задания',
      async () => ((await getReconciliationCursor()) >= originalResult!.seq ? true : null),
      { timeoutMs: 30_000 },
    )

    // П09.1: повреждённое сообщение (нарушена схема) → 400 и запись реестра.
    const malformedResultId = randomUUID()
    const malformedMarker = `${FRAGMENT}-malformed`
    const malformedBody = callbackMessage({
      businessTaskId: taskId,
      resultId: malformedResultId,
      payload: { marker: malformedMarker },
    })
    delete malformedBody.outcome
    const malformed = await postCallback(malformedBody)
    expectApiError(malformed, 400, 'VALIDATION_ERROR')
    const malformedItem = await findInboundError(operator.ctx, taskId, 'MALFORMED_PAYLOAD')
    expect(malformedItem.resultId).toBe(malformedResultId)
    const malformedCard = await getInboundError(operator.ctx, malformedItem.id)
    expect(malformedCard.status).toBe('OPEN')
    expect(
      malformedCard.sanitizedPayload?.resultId,
      'очищенный payload сохранил идентификаторы сообщения',
    ).toBe(malformedResultId)
    expect(
      (malformedCard.sanitizedPayload?.payload as Record<string, unknown> | undefined)?.marker,
      'очищенный payload сохранил бизнес-поля сообщения',
    ).toBe(malformedMarker)
    expect(
      JSON.stringify(malformedCard),
      'сервисный токен не покидает пределы санитизации',
    ).not.toContain(SERVICE_TOKEN)

    // П09.1–2: неаутентифицированное сообщение → 401; тело и идентификаторы
    // не сохраняются, запись без business_task_id.
    const unauthCountBefore = await queryCount(
      'main-db',
      `inbound_errors WHERE error_class = 'UNAUTHENTICATED'`,
    )
    const wrongToken = `wrong-token-${FRAGMENT}`
    const unauthResultId = randomUUID()
    const unauth = await postRawCallback(
      JSON.stringify(callbackMessage({ businessTaskId: taskId, resultId: unauthResultId })),
      wrongToken,
    )
    expectApiError(unauth, 401, 'UNAUTHORIZED')
    expect(
      await queryCount('main-db', `inbound_errors WHERE error_class = 'UNAUTHENTICATED'`),
      'ровно одна новая запись UNAUTHENTICATED',
    ).toBe(unauthCountBefore + 1)
    const unauthId = await newestInboundErrorId('UNAUTHENTICATED')
    expect(unauthId, 'запись неаутентифицированного сообщения найдена').toBeTruthy()
    const unauthCard = await getInboundError(operator.ctx, unauthId!)
    expect(unauthCard.businessTaskId, 'запись без business_task_id (П09.2)').toBeNull()
    expect(unauthCard.sanitizedPayload, 'тело неаутентифицированного не сохранено').toEqual({})
    expect(unauthCard.reprocessable, 'обработка в обход проверки запрещена').toBe(false)
    expect(JSON.stringify(unauthCard), 'неверный токен не сохранён').not.toContain(wrongToken)

    // П09.1–2: сообщение с неизвестным заданием → 409 и запись реестра.
    const unknownTaskId = randomUUID()
    const unknownResultId = randomUUID()
    const unknown = await postCallback(
      callbackMessage({
        businessTaskId: unknownTaskId,
        resultId: unknownResultId,
        payload: { marker: `${FRAGMENT}-unknown` },
      }),
    )
    expectApiError(unknown, 409, 'CONFLICT')
    const unknownItem = await findInboundError(operator.ctx, unknownTaskId, 'UNKNOWN_BUSINESS_TASK')
    expect(unknownItem.resultId).toBe(unknownResultId)

    // П09.2: оператор находит все три записи в общем реестре фильтрами.
    const registryUnauth = await listInboundErrors(operator.ctx, {
      errorClass: 'UNAUTHENTICATED',
      status: 'OPEN',
    })
    expect(
      registryUnauth.content.some((item) => item.id === unauthId),
      'запись без business_task_id присутствует в реестре оператора',
    ).toBe(true)

    // П09.3: бизнес-состояние неизменно — ни получений, ни новых заданий.
    expect(await countReceivedResultsByResultId(malformedResultId), 'получение не записано').toBe(0)
    expect(await countReceivedResultsByResultId(unauthResultId), 'получение не записано').toBe(0)
    expect(await countReceivedResultsByResultId(unknownResultId), 'получение не записано').toBe(0)
    expect(
      await queryCount('main-db', `tasks WHERE business_task_id = '${unknownTaskId}'`),
      'задание не создано из неизвестного сообщения',
    ).toBe(0)
    const unchangedCard = await getOperatorTask(operator.ctx, taskId)
    expect(unchangedCard.actualOutcome, 'фактический исход задания не изменился').toBe('SUCCESS')
    expect(unchangedCard.exchangeState).toBe('PROCESSING_COMPLETED')

    // П09.4: повторная обработка неаутентифицированного в обход проверки
    // отклоняется без попыток и расходования ключей.
    const forbidden = await reprocessInboundError(operator.ctx, unauthId!, randomUUID())
    expectApiError(forbidden, 409, 'INVALID_STATE_TRANSITION')
    expect(await countInboundAttempts(unauthId!), 'попыток обработки нет').toBe(0)
    expect(await countInboundActionKeys(unauthId!), 'ключ не расходован').toBe(0)

    // П09.7: руководитель читает реестр и карточку, его изменяющие действия
    // отклоняются сервером, состояние записи не меняется.
    const managerList = await listInboundErrors(manager.ctx, { errorClass: 'UNAUTHENTICATED' })
    expect(
      managerList.content.some((item) => item.id === unauthId),
      'руководитель находит запись в общем реестре',
    ).toBe(true)
    const managerCard = await getInboundError(manager.ctx, unauthId!)
    expect(managerCard.errorClass).toBe('UNAUTHENTICATED')
    expectApiError(
      await reprocessInboundError(manager.ctx, unauthId!, randomUUID()),
      403,
      'FORBIDDEN',
    )
    expectApiError(
      await resolveInboundError(
        manager.ctx,
        unauthId!,
        randomUUID(),
        `Причина руководителя ${FRAGMENT}`,
      ),
      403,
      'FORBIDDEN',
    )
    expect(
      (await getInboundError(operator.ctx, unauthId!)).status,
      'действия руководителя не изменили запись',
    ).toBe('OPEN')

    // П09.4: ручное разрешение неаутентифицированного с обязательной причиной.
    const reason = `Источник подтвердил сбой аутентификации ${FRAGMENT}`
    const resolved = await resolveInboundError(operator.ctx, unauthId!, randomUUID(), reason)
    expect(resolved.status, `resolve → ${resolved.status} (${resolved.raw})`).toBe(200)
    const resolvedCard = resolved.body as InboundErrorDetails
    expect(resolvedCard.status).toBe('RESOLVED')
    const resolvedEntry = resolvedCard.processingHistory.find((entry) => entry.action === 'RESOLVED')
    expect(resolvedEntry?.actor).toBe(operator.login)
    expect(resolvedEntry?.reason).toBe(reason)
    const resolvedRow = await getInboundErrorRow(unauthId!)
    expect(resolvedRow?.resolvedByLogin).toBe(operator.login)
    expect(resolvedRow?.resolveReason).toBe(reason)

    // П09.5: допустимое сообщение временно необработано (fault-injection через
    // существующий helper блокировки вставки истории, гарантированно снимается).
    const reprocessResultId = randomUUID()
    const failed = await (async () => {
      await installHistoryInsertBlockTrigger()
      try {
        return await postCallback(
          callbackMessage({
            businessTaskId: taskId,
            resultId: reprocessResultId,
            payload: { marker: `${FRAGMENT}-reprocess` },
          }),
        )
      } finally {
        await removeHistoryInsertBlockTrigger()
      }
    })()
    expectApiError(failed, 500, 'INTERNAL_ERROR')
    const reprocessItem = await findInboundError(operator.ctx, taskId, 'TEMPORARILY_UNPROCESSABLE')
    expect(
      await countReceivedResultsByResultId(reprocessResultId),
      'получение откачено вместе с транзакцией',
    ).toBe(0)

    // Причина устранена (триггер снят): reprocess новым ключом обрабатывает
    // сохранённое сообщение, автоматически закрывает ошибку и связывает её с заданием.
    const reprocessKey = randomUUID()
    const processed = await reprocessInboundError(operator.ctx, reprocessItem.id, reprocessKey)
    expect(processed.status, `reprocess → ${processed.status} (${processed.raw})`).toBe(200)
    const processedCard = processed.body as InboundErrorDetails
    expect(processedCard.status, 'ошибка закрыта автоматически').toBe('RESOLVED')
    expect(processedCard.linkedBusinessTaskId, 'ошибка связана с заданием').toBe(taskId)
    expect(await countReceivedResultsByResultId(reprocessResultId), 'получение записано').toBe(1)
    expect(await isActualResult(taskId, reprocessResultId), 'результат стал актуальным').toBe(true)

    // П09.6: повтор с тем же ключом — воспроизведение без второго изменения.
    const replay = await reprocessInboundError(operator.ctx, reprocessItem.id, reprocessKey)
    expect(replay.status).toBe(200)
    expect(await countReceivedResultsByResultId(reprocessResultId), 'второго получения нет').toBe(1)
    expect(await countInboundAttempts(reprocessItem.id, 'SUCCESS')).toBe(1)
    expect(await countInboundActionKeys(reprocessItem.id)).toBe(1)

    // П09.8: новое корректное сообщение обрабатывается без ручного исправления БД.
    const freshResultId = randomUUID()
    const fresh = await postCallback(
      callbackMessage({
        businessTaskId: taskId,
        resultId: freshResultId,
        payload: { marker: `${FRAGMENT}-fresh` },
      }),
    )
    expect(fresh.status, `callback → ${fresh.status} (${fresh.raw})`).toBe(202)
    expect(await countReceivedResultsByResultId(freshResultId), 'получение записано сразу').toBe(1)
    expect(await isActualResult(taskId, freshResultId), 'актуален последний полученный').toBe(true)
    const errorsForTask = await listInboundErrors(operator.ctx, { businessTaskId: taskId })
    expect(
      errorsForTask.content.some((item) => item.resultId === freshResultId),
      'новых ошибок по корректному сообщению нет',
    ).toBe(false)
    const finalCard = await getOperatorTask(operator.ctx, taskId)
    expect(finalCard.actualOutcome).toBe('SUCCESS')
    expect(finalCard.exchangeState).toBe('PROCESSING_COMPLETED')
  } finally {
    await removeHistoryInsertBlockTrigger()
    await disposeAll([operator.ctx, manager.ctx, initiator.ctx])
  }
})

// ---------------------------------------------------------------------------
// Тест 2. П13: потеря callback и восстановление сверкой; расхождение в UI
// ---------------------------------------------------------------------------

test('2. П13: MANUAL_RESULT_DELIVERY без callback — автоматическая и ручная сверка восстанавливают результат; расхождение показано и разрешено', async ({
  browser,
}) => {
  test.setTimeout(420_000)
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  let page: TrackedPage | null = null
  try {
    await setScenario(owner, 'MANUAL_RESULT_DELIVERY')

    // --- Задание A: восстановление автоматической (плановой) сверкой ---
    const a = await createTaskAheadOfReconciliation(
      initiator.ctx,
      operator.ctx,
      `${FRAGMENT} p13-auto`,
      'callback не отправляется, результат доступен только сверке',
    )
    const taskA = a.task.businessTaskId
    // П13.2: основное приложение результат не получило — получений нет
    // (доказано helper'ом), а callback не отправлялся вовсе.
    expect(a.delivery.deliveryMode).toBe('MANUAL')
    expect(a.delivery.deliveryStatus).toBe('PENDING')
    expect(a.delivery.deliveryAttempts, 'callback не отправлялся').toBe(0)

    // П13.3–4: плановая сверка восстанавливает результат без release владельца.
    await waitForActualOutcome(operator.ctx, taskA, 'SUCCESS', 90_000)
    const receivedA = await getReceivedResults(taskA)
    expect(receivedA.length).toBe(1)
    expect(receivedA[0].source, 'получение выполнено сверкой, а не callback').toBe('RECONCILIATION')
    expect(receivedA[0].resultId).toBe(a.delivery.resultId)
    const runA = await getReconciliationRun(receivedA[0].reconciliationRunId!)
    expect(runA?.mode, 'восстановление выполнено плановым запуском').toBe('SCHEDULED')
    expect(runA?.status).toBe('COMPLETED')
    const findingsA = await getFindingsForTask(taskA)
    expect(
      findingsA.some(
        (finding) => finding.type === 'MISSING_INBOUND_RESULT' && finding.resultId === a.delivery.resultId,
      ),
      'расхождение MISSING_INBOUND_RESULT записано',
    ).toBe(true)
    const cursorAfterA = await getReconciliationCursor()
    expect(cursorAfterA, 'курсор прошёл результат A и сохранён').toBeGreaterThanOrEqual(a.delivery.seq)

    // --- Задание B: восстановление отдельно ручной сверкой оператора ---
    interface ManualRecovery {
      taskId: string
      delivery: EmulatorResultDelivery
      run: ReconciliationRunView
    }
    let recovery: ManualRecovery | null = null
    for (let attempt = 0; attempt < 3 && recovery === null; attempt++) {
      const b = await createTaskAheadOfReconciliation(
        initiator.ctx,
        operator.ctx,
        `${FRAGMENT} p13-manual`,
        'восстановление ручным запуском оператора без release владельца',
      )
      const run = await runManualReconciliationRetry(operator.ctx)
      const discrepancy = run.discrepancies.find(
        (entry) => entry.type === 'MISSING_INBOUND_RESULT' && entry.businessTaskId === b.task.businessTaskId,
      )
      if (run.status === 'COMPLETED' && discrepancy) {
        recovery = { taskId: b.task.businessTaskId, delivery: b.delivery, run }
      }
      // Иначе плановая сверка успела первой — попытка с новым заданием.
    }
    expect(recovery, 'ручной запуск сверки восстановил результат B').not.toBeNull()
    const taskB = recovery!.taskId
    const deliveryB = recovery!.delivery
    const manualRun = recovery!.run
    const discrepancyB = manualRun.discrepancies.find((entry) => entry.businessTaskId === taskB)!
    expect(discrepancyB.type).toBe('MISSING_INBOUND_RESULT')
    expect(discrepancyB.resultId).toBe(deliveryB.resultId)
    expect(discrepancyB.detail).toContain('восстановлен этим запуском сверки')

    const receivedB = await getReceivedResults(taskB)
    expect(receivedB.length).toBe(1)
    expect(receivedB[0].source).toBe('RECONCILIATION')
    expect(receivedB[0].reconciliationRunId).toBe(manualRun.runId)
    const runB = await getReconciliationRun(manualRun.runId)
    expect(runB?.mode, 'восстановление выполнено ручным запуском').toBe('MANUAL')
    expect(runB?.status).toBe('COMPLETED')
    await waitForActualOutcome(operator.ctx, taskB, 'SUCCESS', 30_000)
    const findingsB = await getFindingsForTask(taskB)
    expect(
      findingsB.some(
        (finding) => finding.type === 'MISSING_INBOUND_RESULT' && finding.runId === manualRun.runId,
      ),
      'расхождение ручного запуска записано',
    ).toBe(true)
    const cursorAfterB = await getReconciliationCursor()
    expect(cursorAfterB, 'курсор прошёл результат B').toBeGreaterThanOrEqual(deliveryB.seq)
    expect(cursorAfterB, 'курсор не откатился после восстановления A').toBeGreaterThanOrEqual(cursorAfterA)

    // П13.6 (API-представление для UI): ручной запуск с расхождением читается
    // оператором в истории сверок с деталями восстановления.
    const runViewB = await findReconciliationRun(operator.ctx, manualRun.runId)
    expect(runViewB, 'ручной запуск виден в истории сверок API').not.toBeNull()
    const viewDiscrepancy = runViewB!.discrepancies.find((entry) => entry.businessTaskId === taskB)
    expect(viewDiscrepancy?.type).toBe('MISSING_INBOUND_RESULT')
    expect(viewDiscrepancy?.resultId).toBe(deliveryB.resultId)

    // Сквозная связь П09×П13: повреждённое сообщение по восстановленному
    // сверкой заданию фиксируется в реестре и не меняет восстановленное
    // состояние; разрешается оператором с причиной.
    const lateMalformedResultId = randomUUID()
    const lateMalformedBody = callbackMessage({
      businessTaskId: taskB,
      resultId: lateMalformedResultId,
      payload: { marker: `${FRAGMENT}-late` },
    })
    delete lateMalformedBody.outcome
    const lateMalformed = await postCallback(lateMalformedBody)
    expectApiError(lateMalformed, 400, 'VALIDATION_ERROR')
    const lateItem = await findInboundError(operator.ctx, taskB, 'MALFORMED_PAYLOAD')
    expect(await countReceivedResultsByResultId(lateMalformedResultId), 'получение не записано').toBe(0)
    expect(
      (await getOperatorTask(operator.ctx, taskB)).actualOutcome,
      'восстановленное состояние не изменено повреждённым сообщением',
    ).toBe('SUCCESS')
    const lateResolve = await resolveInboundError(
      operator.ctx,
      lateItem.id,
      randomUUID(),
      `Повреждённое сообщение по восстановленному заданию ${FRAGMENT}`,
    )
    expect(lateResolve.status, `resolve → ${lateResolve.status} (${lateResolve.raw})`).toBe(200)
    expect((lateResolve.body as InboundErrorDetails).status).toBe('RESOLVED')

    // П13.6 (UI): расхождение отображается оператору в истории сверок;
    // повторный запуск из UI показывает его разрешение — расхождений больше нет.
    page = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
    await loginInternal(page, INTERNAL_USERS.operator)
    await openReconciliationPage(page)
    await expectHistoryShowsDiscrepancy(page, taskB, deliveryB.resultId)
    await runReconciliationThroughUi(page)
    const statusLine = page.page.getByRole('status').filter({ hasText: 'Запуск от' })
    await expect(statusLine).toContainText('Завершена')
    await expect(statusLine).toContainText('расхождений: 0')
    page.assertClean('оператор: история сверок с расхождением и повторный запуск')

    // П13.5: повторная сверка без неконтролируемых эффектов — курсор не
    // перечитывает учтённые результаты, получения и состояние не меняются.
    const repeatRun = await runManualReconciliationRetry(operator.ctx)
    expect(repeatRun.status).toBe('COMPLETED')
    expect(repeatRun.fetchedResults, 'курсор не перечитывает учтённые результаты').toBe(0)
    expect(repeatRun.discrepancies, 'расхождения разрешены — повторных нет').toHaveLength(0)
    expect((await getReceivedResults(taskA)).length, 'получение A единственное').toBe(1)
    expect((await getReceivedResults(taskB)).length, 'получение B единственное').toBe(1)
    expect((await getOperatorTask(operator.ctx, taskA)).actualOutcome).toBe('SUCCESS')
    expect((await getOperatorTask(operator.ctx, taskB)).actualOutcome).toBe('SUCCESS')
    expect(await getReconciliationCursor(), 'курсор не откатился').toBeGreaterThanOrEqual(cursorAfterB)

    // Владелец ничего не доставлял: оба результата остались PENDING без попыток
    // callback — восстановление выполнено только сверкой (консоль и БД согласованы).
    for (const id of [taskA, taskB]) {
      const delivery = await getEmulatorResultDelivery(id)
      expect(delivery?.deliveryStatus).toBe('PENDING')
      expect(delivery?.deliveryAttempts).toBe(0)
      const consoleResults = await listEmulatorResults(owner, id)
      expect(consoleResults).toHaveLength(1)
      expect(consoleResults[0].delivery.status).toBe('PENDING')
      expect(consoleResults[0].delivery.attempts).toBe(0)
    }
  } finally {
    if (page) await page.page.context().close()
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})
