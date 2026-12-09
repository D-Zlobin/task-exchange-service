import { randomUUID } from 'node:crypto'
import { expect, test, type APIRequestContext } from '@playwright/test'
import {
  disposeAll,
  expectApiError,
  loginMainContext,
  loginOwnerContext,
  SERVICE_TOKEN,
} from '../support/api'
import {
  installHistoryInsertBlockTrigger,
  psql,
  queryCount,
  removeHistoryInsertBlockTrigger,
} from '../support/db'
import {
  createTask,
  getOperatorTask,
  getQueueRow,
  getReceivedResults,
  setScenario,
  waitFor,
} from '../support/delivery'
import { ensureServicesUp } from '../support/compose'
import {
  callbackMessage,
  countInboundActionKeys,
  countInboundAttempts,
  countReceivedResultsByResultId,
  countResultReceivedHistory,
  findInboundError,
  findInboundErrorIdByPayloadMarker,
  getInboundError,
  getInboundErrorRow,
  isActualResult,
  listInboundErrors,
  postCallback,
  postRawCallback,
  reprocessInboundError,
  resolveInboundError,
  type InboundErrorDetails,
} from './support/security'

/**
 * Независимый API/PostgreSQL-набор WP-04-15: приёмочный сценарий П09
 * (docs/spec/06-acceptance-tests.md) и жизненный цикл входящих ошибок против
 * реально запущенных сервисов проектного Compose.
 *
 * Покрытие: повреждённое (неразбираемое и нарушающее схему),
 * неаутентифицированное и неизвестное callback-сообщения; sanitized payload
 * без секретов и неизменность бизнес-состояния до успешной обработки;
 * reprocess допустимого сохранённого сообщения с новым Idempotency-Key и
 * автоматическое закрытие; запрет reprocess для UNAUTHENTICATED; ручное
 * разрешение с причиной, повтор той же причины и конфликт другой; чтение
 * руководителем и отказ его изменяющих действий; восстановление обработки
 * корректным сообщением.
 *
 * Бизнес-состояние меняется только через реальные API. SQL — только SELECT
 * для независимой верификации и временный триггер блокировки вставки истории
 * (общий helper WP-02-12) как детерминированная временная причина сбоя
 * обработки: триггер не изменяет данные и гарантированно снимается в finally
 * и afterAll. Успешный reprocess воспроизводится при пресете UNAVAILABLE:
 * у задания нет внешнего результата, поэтому плановая сверка (период 5 с)
 * не может изменить его состояние посреди сценария. Повторный запуск не
 * требует ручной очистки: все идентификаторы, маркеры и ключи уникальны.
 */

const RUN = randomUUID().slice(0, 8)
const MARKER = `E2E-SEC-${RUN}`
const SERVICES_NEEDED = ['main-db', 'emulator-db', 'backend', 'emulator'] as const

let operator: { ctx: APIRequestContext; login: string }
let manager: { ctx: APIRequestContext; login: string }
let initiator: { ctx: APIRequestContext; login: string }

// Состояние прогона, разделяемое последовательными тестами файла.
let unauthErrorIds: string[] = []
let reprocessTaskId: string
const reprocessResultId = randomUUID()

test.beforeAll(async () => {
  await ensureServicesUp([...SERVICES_NEEDED])
  // Очистка возможных остатков прерванного прогона — до любых проверок.
  await removeHistoryInsertBlockTrigger()
  const owner = await loginOwnerContext()
  try {
    await setScenario(owner, 'NORMAL')
  } finally {
    await owner.dispose()
  }
  operator = await loginMainContext('operator')
  manager = await loginMainContext('manager')
  initiator = await loginMainContext('initiator')
})

test.afterAll(async () => {
  await removeHistoryInsertBlockTrigger()
  const owner = await loginOwnerContext().catch(() => null)
  if (owner) {
    await setScenario(owner, 'NORMAL').catch(() => undefined)
    await owner.dispose()
  }
  await disposeAll([operator?.ctx, manager?.ctx, initiator?.ctx])
})

/** Секреты и маркеры сырого тела не покидают пределы санитизации. */
function expectNoSecrets(details: InboundErrorDetails, secrets: string[]): void {
  const serialized = JSON.stringify(details)
  for (const secret of secrets) {
    expect(serialized.includes(secret), `карточка не содержит секрет "${secret}"`).toBe(false)
  }
}

// ---------------------------------------------------------------------------
// П09.1–3: повреждённые сообщения
// ---------------------------------------------------------------------------

test('1. Повреждённые callback-сообщения: 400, sanitized payload без секретов, состояние неизменно (П09.1–3)', async () => {
  // 1а. Неразбираемое тело (запись без business_task_id): маркер в rawPreview.
  const unparseableMarker = `${MARKER}-unparseable`
  const unparseable = await postRawCallback(`{"marker":"${unparseableMarker}", не-json`)
  expectApiError(unparseable, 400, 'VALIDATION_ERROR')

  const unparseableId = await findInboundErrorIdByPayloadMarker(unparseableMarker)
  expect(unparseableId, 'запись неразбираемого сообщения найдена в БД').toBeTruthy()
  const unparseableCard = await getInboundError(operator.ctx, unparseableId!)
  expect(unparseableCard.errorClass).toBe('MALFORMED_PAYLOAD')
  expect(unparseableCard.status).toBe('OPEN')
  expect(unparseableCard.businessTaskId, 'повреждённое сообщение без business_task_id').toBeNull()
  expect(unparseableCard.reprocessable).toBe(true)
  expect(unparseableCard.sanitizedPayload?.unparseable, 'тело сохранено маркером неразбираемого').toBe(true)
  expect(String(unparseableCard.sanitizedPayload?.rawPreview)).toContain(unparseableMarker)
  expectNoSecrets(unparseableCard, [SERVICE_TOKEN])
  expect(unparseableCard.processingHistory[0]?.action).toBe('RECEIVED')
  expect(unparseableCard.processingHistory[0]?.actor).toBe('SYSTEM')

  // 1б. Разбираемое JSON-тело с нарушением схемы: идентификаторы извлечены,
  // запись находится фильтром реестра по businessTaskId (П09.2).
  const schemaTaskId = randomUUID()
  const schemaResultId = randomUUID()
  const schemaBody = callbackMessage({
    businessTaskId: schemaTaskId,
    resultId: schemaResultId,
    occurredAt: 'не-дата',
    marker: `${MARKER}-schema`,
  })
  delete schemaBody.sequence
  const schemaInvalid = await postCallback(schemaBody)
  expectApiError(schemaInvalid, 400, 'VALIDATION_ERROR')

  const schemaItem = await findInboundError(operator.ctx, schemaTaskId, 'MALFORMED_PAYLOAD')
  expect(schemaItem.resultId).toBe(schemaResultId)
  expect(schemaItem.reprocessable).toBe(true)
  const schemaCard = await getInboundError(operator.ctx, schemaItem.id)
  expect(schemaCard.sanitizedPayload?.marker, 'очищенный payload сохранил бизнес-поля').toBe(
    `${MARKER}-schema`,
  )
  expect(schemaCard.sanitizedPayload?.resultId).toBe(schemaResultId)
  expectNoSecrets(schemaCard, [SERVICE_TOKEN])
  const schemaRow = await getInboundErrorRow(schemaItem.id)
  expect(schemaRow?.authPassed, 'сообщение прошло сервисную аутентификацию').toBe(true)
  expect(schemaRow?.sanitizedPayloadText.includes(SERVICE_TOKEN), 'токен не сохранён').toBe(false)

  // 1в. Ни одно повреждённое сообщение не изменило бизнес-состояние.
  expect(await countReceivedResultsByResultId(schemaResultId), 'получение не записано').toBe(0)
  expect(
    await queryCount('main-db', `tasks WHERE business_task_id = '${schemaTaskId}'`),
    'задание не создано из повреждённого сообщения',
  ).toBe(0)
})

// ---------------------------------------------------------------------------
// П09.1–3 + П09.6: неизвестное задание и идемпотентность неуспешного reprocess
// ---------------------------------------------------------------------------

test('2. Неизвестное задание: 409 и запись UNKNOWN_BUSINESS_TASK; reprocess без устранения причины — FAILED-попытки (П09.2–3, П09.6)', async () => {
  const unknownTaskId = randomUUID()
  const unknownResultId = randomUUID()
  const message = callbackMessage({
    businessTaskId: unknownTaskId,
    resultId: unknownResultId,
    payload: { marker: `${MARKER}-unknown` },
  })
  const rejected = await postCallback(message)
  expectApiError(rejected, 409, 'CONFLICT')

  // Запись реестра с доступными идентификаторами и очищенным payload (П09.2–3).
  const item = await findInboundError(operator.ctx, unknownTaskId, 'UNKNOWN_BUSINESS_TASK')
  expect(item.resultId).toBe(unknownResultId)
  expect(item.operationId).toBe(message.operationId)
  expect(item.reprocessable).toBe(true)
  const card = await getInboundError(operator.ctx, item.id)
  expect(card.sanitizedPayload?.resultId).toBe(unknownResultId)
  expect((card.sanitizedPayload?.payload as Record<string, unknown>)?.marker).toBe(`${MARKER}-unknown`)
  expect(card.diagnostics).toContain(unknownTaskId)
  expectNoSecrets(card, [SERVICE_TOKEN])

  // Бизнес-состояние не изменилось: ни получения, ни задания.
  expect(await countReceivedResultsByResultId(unknownResultId), 'получение не записано').toBe(0)
  expect(
    await queryCount('main-db', `tasks WHERE business_task_id = '${unknownTaskId}'`),
    'задание не создано',
  ).toBe(0)

  // Причина не устранена (задание никогда не появится): reprocess фиксирует
  // FAILED-попытку, ошибка остаётся открытой, бизнес-состояние неизменно.
  const key = randomUUID()
  const first = await reprocessInboundError(operator.ctx, item.id, key)
  expect(first.status, `reprocess → ${first.status} (${first.raw})`).toBe(200)
  const firstCard = first.body as InboundErrorDetails
  expect(firstCard.status, 'ошибка остаётся открытой').toBe('OPEN')
  expect(firstCard.linkedBusinessTaskId).toBeNull()
  expect(
    firstCard.processingHistory.some(
      (entry) => entry.action === 'REPROCESS_ATTEMPTED' && entry.actor === operator.login,
    ),
    'история содержит неуспешную попытку оператора',
  ).toBe(true)
  expect(await countInboundAttempts(item.id, 'FAILED'), 'одна FAILED-попытка').toBe(1)
  expect(await countInboundActionKeys(item.id), 'один ключ действия').toBe(1)

  // П09.6: повтор с тем же Idempotency-Key — воспроизведение без второго изменения.
  const replay = await reprocessInboundError(operator.ctx, item.id, key)
  expect(replay.status, 'повтор с тем же ключом').toBe(200)
  expect((replay.body as InboundErrorDetails).status).toBe('OPEN')
  expect(await countInboundAttempts(item.id, 'FAILED'), 'второй попытки нет').toBe(1)
  expect(await countInboundActionKeys(item.id), 'второй ключ не расходован').toBe(1)

  // Намеренный новый ключ — новая попытка (история пополняется, прошлое не переписывается).
  const second = await reprocessInboundError(operator.ctx, item.id, randomUUID())
  expect(second.status).toBe(200)
  expect(await countInboundAttempts(item.id, 'FAILED'), 'вторая FAILED-попытка добавлена').toBe(2)
  expect(
    await countReceivedResultsByResultId(unknownResultId),
    'бизнес-состояние по-прежнему неизменно',
  ).toBe(0)
})

// ---------------------------------------------------------------------------
// П09.1–4: неаутентифицированные сообщения
// ---------------------------------------------------------------------------

test('3. Неаутентифицированные сообщения: 401, тело и токен не сохраняются, reprocess запрещён (П09.1–4)', async () => {
  const wrongToken = `wrong-token-${MARKER}`
  const countBefore = await queryCount(
    'main-db',
    `inbound_errors WHERE error_class = 'UNAUTHENTICATED'`,
  )

  const wouldBeResultId = randomUUID()
  const body = JSON.stringify(
    callbackMessage({ resultId: wouldBeResultId, payload: { marker: MARKER } }),
  )
  const anonymous = await postRawCallback(body, null)
  expectApiError(anonymous, 401, 'UNAUTHORIZED')
  const wrong = await postRawCallback(body, wrongToken)
  expectApiError(wrong, 401, 'UNAUTHORIZED')

  // Ровно две новые записи UNAUTHENTICATED; идентификаторы из тела не извлекаются.
  expect(
    await queryCount('main-db', `inbound_errors WHERE error_class = 'UNAUTHENTICATED'`),
    'ровно две новые записи реестра',
  ).toBe(countBefore + 2)
  const idsRaw = await psql(
    'main-db',
    `SELECT public_id FROM inbound_errors WHERE error_class = 'UNAUTHENTICATED' ORDER BY id DESC LIMIT 2`,
  )
  unauthErrorIds = idsRaw.split('\n').filter((line) => line.length > 0)
  expect(unauthErrorIds.length).toBe(2)

  for (const id of unauthErrorIds) {
    const card = await getInboundError(operator.ctx, id)
    expect(card.errorClass).toBe('UNAUTHENTICATED')
    expect(card.status).toBe('OPEN')
    expect(card.businessTaskId, 'запись без business_task_id (П09.2)').toBeNull()
    expect(card.resultId).toBeNull()
    expect(card.reprocessable, 'обработка в обход проверки запрещена').toBe(false)
    expect(card.sanitizedPayload, 'тело неаутентифицированного сообщения не сохранено').toEqual({})
    expectNoSecrets(card, [SERVICE_TOKEN, wrongToken, MARKER])
    const row = await getInboundErrorRow(id)
    expect(row?.authPassed).toBe(false)
    expect(row?.sanitizedPayloadText).toBe('{}')
    expect(row?.diagnostic.includes(wrongToken), 'неверный токен не сохранён').toBe(false)
  }

  // Бизнес-состояние не изменилось.
  expect(await countReceivedResultsByResultId(wouldBeResultId), 'получение не записано').toBe(0)

  // П09.4: повторная обработка в обход проверки отклоняется 409 без попыток и ключей.
  const forbidden = await reprocessInboundError(operator.ctx, unauthErrorIds[0], randomUUID())
  expectApiError(forbidden, 409, 'INVALID_STATE_TRANSITION')
  expect(await countInboundAttempts(unauthErrorIds[0]), 'попыток нет').toBe(0)
  expect(await countInboundActionKeys(unauthErrorIds[0]), 'ключ не расходован').toBe(0)
  const stillOpen = await getInboundError(operator.ctx, unauthErrorIds[0])
  expect(stillOpen.status).toBe('OPEN')
})

// ---------------------------------------------------------------------------
// П09.7: руководитель читает, но не изменяет
// ---------------------------------------------------------------------------

test('4. Руководитель читает реестр и карточку, его reprocess/resolve отклоняются 403 (П09.7)', async () => {
  const target = unauthErrorIds[1]

  const list = await listInboundErrors(manager.ctx, { errorClass: 'UNAUTHENTICATED' })
  expect(
    list.content.some((item) => item.id === target),
    'руководитель находит запись в общем реестре',
  ).toBe(true)
  const card = await getInboundError(manager.ctx, target)
  expect(card.errorClass).toBe('UNAUTHENTICATED')
  expect(card.reprocessable).toBe(false)

  const reprocess = await reprocessInboundError(manager.ctx, target, randomUUID())
  expectApiError(reprocess, 403, 'FORBIDDEN')
  const resolve = await resolveInboundError(
    manager.ctx,
    target,
    randomUUID(),
    `Причина руководителя ${MARKER}`,
  )
  expectApiError(resolve, 403, 'FORBIDDEN')

  // Состояние записи не изменилось ни одним действием руководителя.
  const after = await getInboundError(operator.ctx, target)
  expect(after.status).toBe('OPEN')
  expect(after.processingHistory.filter((entry) => entry.action !== 'RECEIVED')).toEqual([])
  expect(await countInboundAttempts(target)).toBe(0)
  expect(await countInboundActionKeys(target)).toBe(0)
})

// ---------------------------------------------------------------------------
// П09.4: ручное разрешение с причиной, повторы и конфликты
// ---------------------------------------------------------------------------

test('5. Ручное разрешение: обязательная причина, повтор той же без события, конфликт другой (П09.4)', async () => {
  const target = unauthErrorIds[0]
  const reason = `Технический сбой источника, подтверждено владельцем ${MARKER}`

  // Без причины — ошибка валидации, ключ не расходуется.
  const noReason = await resolveInboundError(operator.ctx, target, randomUUID(), '   ')
  const noReasonError = expectApiError(noReason, 400, 'VALIDATION_ERROR')
  expect(
    noReasonError.fieldErrors?.some((field) => field.field === 'reason'),
    'ошибка привязана к полю reason',
  ).toBe(true)
  expect(await countInboundActionKeys(target), 'ключ без причины не расходован').toBe(0)

  // Разрешение с причиной.
  const resolveKey = randomUUID()
  const resolved = await resolveInboundError(operator.ctx, target, resolveKey, reason)
  expect(resolved.status, `resolve → ${resolved.status} (${resolved.raw})`).toBe(200)
  const resolvedCard = resolved.body as InboundErrorDetails
  expect(resolvedCard.status).toBe('RESOLVED')
  expect(resolvedCard.reprocessable).toBe(false)
  const resolvedEntry = resolvedCard.processingHistory.find((entry) => entry.action === 'RESOLVED')
  expect(resolvedEntry?.actor).toBe(operator.login)
  expect(resolvedEntry?.reason).toBe(reason)
  const rowAfterResolve = await getInboundErrorRow(target)
  expect(rowAfterResolve?.resolvedByLogin).toBe(operator.login)
  expect(rowAfterResolve?.resolveReason).toBe(reason)
  expect(rowAfterResolve?.resolvedAtEpoch).toBeTruthy()

  // Повтор тем же ключом — воспроизведение результата.
  const replaySameKey = await resolveInboundError(operator.ctx, target, resolveKey, reason)
  expect(replaySameKey.status).toBe(200)
  expect(await countInboundActionKeys(target), 'один ключ на ошибку').toBe(1)

  // Повтор новым ключом с той же канонической причиной (иной регистр и пробелы) —
  // без нового события и без расходования ключа.
  const replaySameReason = await resolveInboundError(
    operator.ctx,
    target,
    randomUUID(),
    `  ${reason.toUpperCase()}  `,
  )
  expect(replaySameReason.status, 'повтор той же причины').toBe(200)
  expect((replaySameReason.body as InboundErrorDetails).status).toBe('RESOLVED')
  expect(await countInboundActionKeys(target), 'новый ключ не расходован').toBe(1)
  const rowAfterReplay = await getInboundErrorRow(target)
  expect(rowAfterReplay?.resolvedAtEpoch, 'время первого решения не переписано').toBe(
    rowAfterResolve?.resolvedAtEpoch,
  )
  expect(rowAfterReplay?.resolveReason, 'первая причина не переписана').toBe(reason)
  const cardAfterReplay = await getInboundError(operator.ctx, target)
  expect(
    cardAfterReplay.processingHistory.filter((entry) => entry.action === 'RESOLVED').length,
    'событие RESOLVED единственное',
  ).toBe(1)

  // Другая причина после разрешения — конфликт, первая запись не переписывается.
  const differentReason = await resolveInboundError(
    operator.ctx,
    target,
    randomUUID(),
    `Другая причина ${MARKER}`,
  )
  expectApiError(differentReason, 409, 'CONFLICT')
  const rowAfterConflict = await getInboundErrorRow(target)
  expect(rowAfterConflict?.resolveReason).toBe(reason)

  // Тот же ключ с другой причиной — конфликт идемпотентности.
  const keyConflict = await resolveInboundError(
    operator.ctx,
    target,
    resolveKey,
    `Иная причина ${MARKER}`,
  )
  expectApiError(keyConflict, 409, 'IDEMPOTENCY_CONFLICT')

  // Reprocess разрешённой ошибки запрещён.
  const reprocessResolved = await reprocessInboundError(operator.ctx, target, randomUUID())
  expectApiError(reprocessResolved, 409, 'INVALID_STATE_TRANSITION')

  // Вторая неаутентифицированная запись осталась нетронутой.
  const untouched = await getInboundError(operator.ctx, unauthErrorIds[1])
  expect(untouched.status).toBe('OPEN')
})

// ---------------------------------------------------------------------------
// П09.5–6: успешный reprocess после устранения причины
// ---------------------------------------------------------------------------

test('6. Reprocess допустимого сообщения: новый ключ, автоматическое закрытие и связь с заданием (П09.5–6)', async () => {
  const owner = await loginOwnerContext()
  try {
    // UNAVAILABLE: у задания нет внешнего результата, поэтому плановая сверка
    // не может завершить обмен посреди сценария — состояние детерминировано.
    await setScenario(owner, 'UNAVAILABLE')

    // Реальное задание через API инициатора; ждём первой неудачной доставки —
    // стабильного состояния PENDING_RETRY до окна сбоя.
    const task = await createTask(
      initiator.ctx,
      `${MARKER} задание временной ошибки`,
      'callback будет временно необработан, затем обработан повторно',
    )
    reprocessTaskId = task.businessTaskId
    await waitFor(
      `очередь ${reprocessTaskId} в PENDING_RETRY`,
      async () => {
        const queue = await getQueueRow(reprocessTaskId)
        return queue?.exchangeState === 'PENDING_RETRY' ? queue : null
      },
      { timeoutMs: 60_000 },
    )

    // Временная причина: вставка истории блокируется триггером; сообщение
    // корректное и допустимое, но обработка откатывается целиком.
    const failure = await (async () => {
      await installHistoryInsertBlockTrigger()
      try {
        return await postCallback(
          callbackMessage({
            businessTaskId: reprocessTaskId,
            resultId: reprocessResultId,
            payload: { marker: `${MARKER}-reprocess` },
          }),
        )
      } finally {
        await removeHistoryInsertBlockTrigger()
      }
    })()
    expectApiError(failure, 500, 'INTERNAL_ERROR')

    // Ошибка класса TEMPORARILY_UNPROCESSABLE; бизнес-состояние не изменилось:
    // ни получения, ни события истории, ни сдвига обмена и фактического исхода.
    const item = await findInboundError(operator.ctx, reprocessTaskId, 'TEMPORARILY_UNPROCESSABLE')
    expect(item.resultId).toBe(reprocessResultId)
    expect(item.reprocessable).toBe(true)
    const failedCard = await getInboundError(operator.ctx, item.id)
    expect(failedCard.sanitizedPayload?.resultId).toBe(reprocessResultId)
    expectNoSecrets(failedCard, [SERVICE_TOKEN])
    expect(await countReceivedResultsByResultId(reprocessResultId), 'получение откачено').toBe(0)
    expect(
      await countResultReceivedHistory(reprocessTaskId, reprocessResultId),
      'история без события получения',
    ).toBe(0)
    const queueBefore = await getQueueRow(reprocessTaskId)
    expect(queueBefore?.exchangeState, 'обмен не сдвинулся').toBe('PENDING_RETRY')
    const cardBefore = await getOperatorTask(operator.ctx, reprocessTaskId)
    expect(cardBefore.actualOutcome, 'фактический исход не изменился').toBe('NOT_CONFIRMED')
    expect(cardBefore.acceptConfirmed, 'приём не подтверждался').toBe(false)

    // Причина устранена (триггер снят): reprocess новым ключом обрабатывает
    // сохранённое сообщение и автоматически закрывает ошибку.
    const reprocessKey = randomUUID()
    const processed = await reprocessInboundError(operator.ctx, item.id, reprocessKey)
    expect(processed.status, `reprocess → ${processed.status} (${processed.raw})`).toBe(200)
    const processedCard = processed.body as InboundErrorDetails
    expect(processedCard.status, 'ошибка закрыта автоматически').toBe('RESOLVED')
    expect(processedCard.linkedBusinessTaskId, 'ошибка связана с заданием').toBe(reprocessTaskId)
    expect(processedCard.reprocessable).toBe(false)
    const actions = processedCard.processingHistory.map((entry) => entry.action)
    expect(actions).toContain('RECEIVED')
    expect(actions).toContain('REPROCESS_SUCCEEDED')
    expect(actions).toContain('RESOLVED')
    const autoResolved = processedCard.processingHistory.find((entry) => entry.action === 'RESOLVED')
    expect(autoResolved?.reason, 'служебная причина автоматического закрытия').toContain(
      'автоматически',
    )

    // Эффекты обработки: получение записано общим обработчиком, указатель
    // актуальности и состояние обмена обновлены, история пополнена.
    expect(await countReceivedResultsByResultId(reprocessResultId), 'получение записано').toBe(1)
    const receipts = await getReceivedResults(reprocessTaskId)
    const mine = receipts.filter((row) => row.resultId === reprocessResultId)
    expect(mine.length).toBe(1)
    expect(mine[0].source).toBe('CALLBACK')
    expect(mine[0].outcome).toBe('SUCCESS')
    expect(await isActualResult(reprocessTaskId, reprocessResultId), 'результат стал актуальным').toBe(
      true,
    )
    expect(await countResultReceivedHistory(reprocessTaskId, reprocessResultId), 'событие истории').toBe(1)
    const queueAfter = await getQueueRow(reprocessTaskId)
    expect(queueAfter?.exchangeState).toBe('PROCESSING_COMPLETED')
    const cardAfter = await getOperatorTask(operator.ctx, reprocessTaskId)
    expect(cardAfter.actualOutcome).toBe('SUCCESS')
    expect(cardAfter.exchangeState).toBe('PROCESSING_COMPLETED')

    const rowAfter = await getInboundErrorRow(item.id)
    expect(rowAfter?.status).toBe('RESOLVED')
    expect(rowAfter?.resolvedByLogin).toBe(operator.login)
    expect(rowAfter?.linkedBusinessTaskId).toBe(reprocessTaskId)
    expect(await countInboundAttempts(item.id, 'SUCCESS'), 'одна успешная попытка').toBe(1)
    expect(await countInboundActionKeys(item.id), 'один ключ').toBe(1)

    // П09.6: повтор с тем же ключом не создаёт второе изменение.
    const replay = await reprocessInboundError(operator.ctx, item.id, reprocessKey)
    expect(replay.status).toBe(200)
    expect((replay.body as InboundErrorDetails).status).toBe('RESOLVED')
    expect(await countReceivedResultsByResultId(reprocessResultId), 'второго получения нет').toBe(1)
    expect(await countInboundAttempts(item.id, 'SUCCESS')).toBe(1)
    expect(await countInboundActionKeys(item.id)).toBe(1)

    // Намеренный новый ключ по уже разрешённой ошибке — конфликт перехода.
    const again = await reprocessInboundError(operator.ctx, item.id, randomUUID())
    expectApiError(again, 409, 'INVALID_STATE_TRANSITION')
    expect(await countReceivedResultsByResultId(reprocessResultId)).toBe(1)
  } finally {
    await setScenario(owner, 'NORMAL')
    await owner.dispose()
  }
})

// ---------------------------------------------------------------------------
// П09.8: восстановление обработки корректным сообщением
// ---------------------------------------------------------------------------

test('7. Корректное новое сообщение обрабатывается без ручного исправления БД (П09.8)', async () => {
  expect(reprocessTaskId, 'задание сценария reprocess создано').toBeTruthy()
  const freshResultId = randomUUID()
  const accepted = await postCallback(
    callbackMessage({
      businessTaskId: reprocessTaskId,
      resultId: freshResultId,
      payload: { marker: `${MARKER}-fresh` },
    }),
  )
  expect(accepted.status, `callback → ${accepted.status} (${accepted.raw})`).toBe(202)
  const body = accepted.body as { receivedAt: string }
  expect(typeof body.receivedAt, 'фактическое время получения').toBe('string')

  expect(await countReceivedResultsByResultId(freshResultId), 'получение записано сразу').toBe(1)
  expect(await isActualResult(reprocessTaskId, freshResultId), 'актуален последний полученный').toBe(true)
  expect(await countResultReceivedHistory(reprocessTaskId, freshResultId), 'событие истории').toBe(1)
  const card = await getOperatorTask(operator.ctx, reprocessTaskId)
  expect(card.actualOutcome).toBe('SUCCESS')
  expect(card.exchangeState).toBe('PROCESSING_COMPLETED')

  // В реестре ошибок новых записей по этому сообщению нет.
  const errors = await listInboundErrors(operator.ctx, { businessTaskId: reprocessTaskId })
  for (const item of errors.content) {
    expect(item.resultId, 'новых ошибок по заданию нет').not.toBe(freshResultId)
  }

  // Синтетический обмен не породил внешнего исполнения: приём в эмулятор
  // отклонялся пресетом UNAVAILABLE, поэтому исполнений и результатов нет,
  // а все журнальные операции — временные отказы.
  expect(
    await queryCount(
      'emulator-db',
      `execution e JOIN external_task t ON t.id = e.task_id
       WHERE t.business_task_id = '${reprocessTaskId}'`,
    ),
    'бизнес-исполнение во внешнем сервисе отсутствует',
  ).toBe(0)
  expect(
    await queryCount(
      'emulator-db',
      `result r JOIN external_task t ON t.id = r.task_id
       WHERE t.business_task_id = '${reprocessTaskId}'`,
    ),
    'внешний результат отсутствует',
  ).toBe(0)
  expect(
    await queryCount(
      'emulator-db',
      `incoming_operation io JOIN external_task t ON t.id = io.task_id
       WHERE t.business_task_id = '${reprocessTaskId}' AND io.outcome <> 'TEMPORARY_ERROR'`,
    ),
    'все операции эмулятора — временные отказы пресета UNAVAILABLE',
  ).toBe(0)
})
