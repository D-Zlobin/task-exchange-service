import { randomUUID } from 'node:crypto'
import { expect, test } from '@playwright/test'
import {
  disposeAll,
  getJson,
  loginMainContext,
  loginOwnerContext,
  type ExternalTaskDetail,
  type TaskDetails,
} from '../../support/api'
import { ALL_SERVICES, ensureServicesUp } from '../../support/compose'
import {
  countHistoryEvents,
  countTasksByTitle,
  createTask,
  expectEmulatorJournalsPreserved,
  getEmulatorResultDelivery,
  getEmulatorTaskStats,
  getOperatorTask,
  getQueueRow,
  getReceivedResults,
  listEmulatorResults,
  listOperatorResults,
  runManualReconciliation,
  setScenario,
  snapshotEmulatorJournals,
  waitFor,
  waitForActualOutcome,
  waitForOperatorTask,
} from '../../support/delivery'
import {
  auditEntriesForResult,
  createCorrectedResult,
  csvTaskIds,
  epochSeconds,
  findReportItems,
  getActualResultPointer,
  getExecutionsReportCsv,
  listOperatorExternalAudit,
  listOwnerAudit,
  releaseResults,
} from '../../integration/support/corrected-results'
import { snapshotReceivedResultRows, snapshotTaskHistoryRows } from './support/journals'

/**
 * WP-05-07 (шаг 5, волна 5A): полный сценарий П12
 * (docs/spec/06-acceptance-tests.md) на итоговом объединённом состоянии —
 * дубли result_id, исправленный результат с обратным порядком occurred_at,
 * актуальные JSON/CSV-отчёты, внешний аудит и независимость прошлых журналов
 * обеих систем. Окружение — выделенный Compose проекта secreate-s5-g
 * (порты 57080/57081/57000/57432/57433), результаты —
 * e2e/test-results/step5/wp05-07.
 *
 * Переиспользование доказанного (без дублирования проверок):
 * - WP-04-16 (tests/integration/corrected-results-reports.spec.ts, тест 6)
 *   уже доказал callback-first порядок П12 [первичный, дубль, исправленный]
 *   с точными счётчиками; здесь тот же набор helpers
 *   (integration/support/corrected-results), но новая сквозная связь —
 *   канальная атрибуция каждого получения и доступность результата через
 *   сверку до ручного callback владельца;
 * - UI-видимость release-дубля обеим ролями доказана WP-03-15
 *   (tests/delivery-ui.spec.ts, «П11/П12»), восстановление сверкой как
 *   критерий П13 — WP-03-14 (tests/delivery-resilience.spec.ts, тест 9);
 * - дайджесты журналов эмулятора (support/delivery) здесь применены к новому
 *   случаю: неизменность записей через последующие доставки результатов
 *   (WP-03-14 проверял их через перезапуск эмулятора).
 *
 * Граница П12/П13: дополнительная проверка WP-05-07 доказывает только
 * доступность сохранённого результата через сверку до ручного callback
 * (канал получения RECONCILIATION при нуле попыток доставки эмулятором).
 * Критерии П13 — сохранение курсора, расхождения и их разрешение, безопасность
 * повторных запусков — здесь не проверяются, они объём WP-05-06.
 *
 * Детерминизм: плановая сверка (тик ~5 с) видит удержанные результаты сразу
 * (эмулятор выдаёт их независимо от delivery_status), поэтому сценарий сам
 * фиксирует курсор ручными запусками сверки до каждой команды release —
 * гонка каналов устранена, порядок получений и счётчики точные. Ожидания не
 * ослаблены: каждое получение, событие истории и запись аудита проверяется
 * точно. Повторный запуск не требует ручной очистки: уникальные UUID/ключи
 * прогона, пресет восстанавливается в NORMAL после теста.
 */

const RUN = randomUUID().slice(0, 8)
const FRAGMENT = `E2E-WP0507-${RUN}`

/** Окно отчётов/аудита прогона: чуть раньше старта теста, UTC ISO. */
function reportWindowStart(): string {
  return new Date(Date.now() - 60_000).toISOString()
}

test.beforeAll(async () => {
  await ensureServicesUp(ALL_SERVICES)
  // На случай прерванного предыдущего прогона пресет мог остаться аварийным.
  const owner = await loginOwnerContext()
  try {
    await setScenario(owner, 'NORMAL')
  } finally {
    await owner.dispose()
  }
})

test.afterEach(async () => {
  // Восстановление среды после любого исхода: сервисы подняты, пресет NORMAL.
  await ensureServicesUp(ALL_SERVICES)
  const owner = await loginOwnerContext()
  try {
    await setScenario(owner, 'NORMAL')
  } finally {
    await owner.dispose()
  }
})

// ---------------------------------------------------------------------------
// П12 целиком: сохранённый успех без callback → доступность сверкой →
// release и отдельный дубль → исправленный результат с ранним occurred_at →
// актуальность последнего полученного → порядок сообщений оператора →
// отчёты/история/аудит → неизменность прежних записей обеих систем
// ---------------------------------------------------------------------------

test('П12: дубль result_id, исправленный результат и сверка до callback; прежние журналы неизменны', async () => {
  test.setTimeout(300_000)
  const since = reportWindowStart()
  const owner = await loginOwnerContext()
  const initiator = await loginMainContext('initiator')
  const operator = await loginMainContext('operator')
  try {
    await setScenario(owner, 'MANUAL_RESULT_DELIVERY')
    const title = `${FRAGMENT} p12-duplicates`
    const task = await createTask(
      initiator.ctx,
      title,
      'дубли и обратный порядок результатов на итоговом состоянии',
    )
    const taskId = task.businessTaskId

    // П12.1: эмулятор сохранил успешный результат без callback. Плановая
    // сверка (~5 с) может восстановить его до первого опроса карточки, поэтому
    // ожидание принимает оба согласованных состояния обмена; сохранность
    // результата без callback доказывается журналом эмулятора ниже.
    await waitForOperatorTask(
      operator.ctx,
      taskId,
      'приём подтверждён, результат удержан или уже восстановлен сверкой',
      (current) =>
        current.acceptConfirmed &&
        (current.exchangeState === 'PENDING_RESULT' || current.exchangeState === 'PROCESSING_COMPLETED'),
      60_000,
    )
    const held = await listEmulatorResults(owner, taskId)
    expect(held, 'успех сохранён эмулятором без callback').toHaveLength(1)
    const first = held[0]
    expect(first.source).toBe('EXECUTION')
    expect(first.outcome).toBe('SUCCESS')
    const heldDelivery = await getEmulatorResultDelivery(taskId)
    expect(heldDelivery?.deliveryMode).toBe('MANUAL')
    expect(heldDelivery?.deliveryStatus).toBe('PENDING')
    expect(heldDelivery?.deliveryAttempts, 'callback не отправлялся').toBe(0)

    // Дополнительная проверка WP-05-07: результат доступен через сверку до
    // ручного callback владельца. Ручной запуск лишь фиксирует момент: тот же
    // результат восстановила бы и плановая сверка, поэтому режим запуска не
    // утверждается (атрибуция запусков — критерий П13, объём WP-05-06).
    const reconRun = await runManualReconciliation(operator.ctx)
    expect(reconRun.status).toBe('COMPLETED')
    await waitForActualOutcome(operator.ctx, taskId, 'SUCCESS', 30_000)
    const receiptsAfterRecon = await getReceivedResults(taskId)
    expect(receiptsAfterRecon, 'ровно одно получение до всякого callback').toHaveLength(1)
    expect(receiptsAfterRecon[0].resultId).toBe(first.resultId)
    expect(receiptsAfterRecon[0].source, 'получение выполнено сверкой').toBe('RECONCILIATION')
    expect(receiptsAfterRecon[0].reconciliationRunId).not.toBeNull()
    const stillHeld = await getEmulatorResultDelivery(taskId)
    expect(stillHeld?.deliveryStatus, 'эмулятор callback не доставлял').toBe('PENDING')
    expect(stillHeld?.deliveryAttempts).toBe(0)

    // Актуальный успех попал в отчёты: одна строка JSON и строка CSV.
    const successItems = await findReportItems(operator.ctx, taskId, { from: since })
    expect(successItems, 'успех в общем JSON-отчёте ровно один раз').toHaveLength(1)
    expect(successItems[0].title).toBe(title)
    expect(successItems[0].manualClosePreceded).toBe(false)
    expect(
      Math.abs(epochSeconds(successItems[0].occurredAt) - epochSeconds(first.occurredAt)),
      'occurredAt отчёта — от полученного результата',
    ).toBeLessThan(1)
    expect(csvTaskIds(await getExecutionsReportCsv(operator.ctx, { from: since }))).toContain(taskId)

    // П12.2: владелец доставляет result_id — первый callback того же результата.
    const firstRelease = await releaseResults(owner, [first.resultId])
    expect(firstRelease.deliveries).toHaveLength(1)
    expect(firstRelease.deliveries[0].resultId).toBe(first.resultId)
    expect(firstRelease.deliveries[0].deliveredAt, 'время доставки зафиксировано').toBeTruthy()
    await waitFor(
      'callback-доставка сохранена основным приложением',
      async () => {
        const rows = await getReceivedResults(taskId)
        return rows.length === 2 && rows[1].source === 'CALLBACK' ? rows : null
      },
      { timeoutMs: 30_000 },
    )
    expect(await getActualResultPointer(taskId)).toEqual({
      resultId: first.resultId,
      outcome: 'SUCCESS',
    })
    const afterFirstRelease = await getOperatorTask(operator.ctx, taskId)
    expect(afterFirstRelease.actualOutcome).toBe('SUCCESS')
    expect(afterFirstRelease.exchangeState).toBe('PROCESSING_COMPLETED')
    expect(
      await findReportItems(operator.ctx, taskId, { from: since }),
      'пересечение каналов не плодит строки отчёта',
    ).toHaveLength(1)

    // П12.2: отдельная команда доставляет ту же копию повторно — новая запись
    // получения без неконтролируемых побочных эффектов.
    const duplicateRelease = await releaseResults(owner, [first.resultId])
    expect(duplicateRelease.deliveries).toHaveLength(1)
    await waitFor(
      'повторная доставка сохранена отдельной записью',
      async () => {
        const rows = await getReceivedResults(taskId)
        return rows.length === 3 ? rows : null
      },
      { timeoutMs: 30_000 },
    )
    const afterDuplicate = await getReceivedResults(taskId)
    expect(afterDuplicate.map((row) => row.source)).toEqual([
      'RECONCILIATION',
      'CALLBACK',
      'CALLBACK',
    ])
    expect(new Set(afterDuplicate.map((row) => row.resultId))).toEqual(new Set([first.resultId]))
    expect(await countTasksByTitle(title), 'дубли не создают задания').toBe(1)
    expect((await getOperatorTask(operator.ctx, taskId)).actualOutcome).toBe('SUCCESS')
    expect(await findReportItems(operator.ctx, taskId, { from: since })).toHaveLength(1)
    expect((await getEmulatorTaskStats(taskId)).executions, 'исполнение одно').toBe(1)

    // Снапшот прежних записей основной БД: в конце теста они обязаны остаться
    // байт-в-байт теми же (П12.6).
    const receiptsSnapshot = await snapshotReceivedResultRows(taskId)
    expect(receiptsSnapshot).toHaveLength(3)
    const historySnapshot = await snapshotTaskHistoryRows(taskId)
    expect(historySnapshot.length, 'история уже содержит создание, доставку и получения').toBeGreaterThanOrEqual(3)

    // П12.3: исправленный результат — новый result_id, иной исход и более
    // ранний occurred_at; исполнение не переписывается.
    const earlierOccurredAt = new Date(Date.parse(first.occurredAt) - 3_600_000).toISOString()
    const correctedMessage = `Исправленный исход: обработка отклонена контролем качества (${RUN})`
    const { view: corrected } = await createCorrectedResult(owner, taskId, {
      outcome: 'FAILURE',
      errorMessage: correctedMessage,
      occurredAt: earlierOccurredAt,
    })
    expect(corrected.resultId, 'исправленный результат — новый result_id').not.toBe(first.resultId)
    expect(corrected.source).toBe('CORRECTED')
    const journal = await listEmulatorResults(owner, taskId)
    expect(journal.map((entry) => entry.source).sort()).toEqual(['CORRECTED', 'EXECUTION'])
    const correctedEntry = journal.find((entry) => entry.resultId === corrected.resultId)
    expect(correctedEntry, 'исправленный результат в журнале владельца').toBeTruthy()
    expect(
      epochSeconds(correctedEntry!.occurredAt),
      'occurred_at исправленного раньше первичного',
    ).toBeLessThan(epochSeconds(first.occurredAt))
    expect(correctedEntry!.delivery.status, 'удержан ручным пресетом').toBe('PENDING')
    expect(correctedEntry!.delivery.attempts).toBe(0)
    expect((await getEmulatorTaskStats(taskId)).executions, 'исполнение по-прежнему одно').toBe(1)

    // Снапшот журналов эмулятора до доставок исправленного результата:
    // последующие release дописывают только append-only команды/попытки/аудит
    // и переводят delivery_status, содержимое прежних записей неизменно.
    const journalsSnapshot = await snapshotEmulatorJournals()

    // П12.4 + доступность: сверка получает исправленный результат до его
    // callback; актуален последний полученный исход, а не поздний occurred_at.
    const correctedReconRun = await runManualReconciliation(operator.ctx)
    expect(correctedReconRun.status).toBe('COMPLETED')
    await waitForActualOutcome(operator.ctx, taskId, 'FAILURE', 30_000)
    const receiptsAfterCorrectedRecon = await getReceivedResults(taskId)
    expect(receiptsAfterCorrectedRecon).toHaveLength(4)
    expect(receiptsAfterCorrectedRecon[3].resultId).toBe(corrected.resultId)
    expect(receiptsAfterCorrectedRecon[3].source).toBe('RECONCILIATION')
    expect(await getActualResultPointer(taskId)).toEqual({
      resultId: corrected.resultId,
      outcome: 'FAILURE',
    })
    const correctedHeld = (await listEmulatorResults(owner, taskId)).find(
      (entry) => entry.resultId === corrected.resultId,
    )
    expect(correctedHeld?.delivery.status, 'callback исправленного ещё не отправлялся').toBe('PENDING')
    expect(correctedHeld?.delivery.attempts).toBe(0)

    // Отчёты обновлены без удаления истории: актуальная ошибка исключает
    // задание из JSON и CSV, полученные записи сохраняются (проверка ниже).
    expect(
      await findReportItems(operator.ctx, taskId, { from: since }),
      'актуальная ошибка исключает задание из JSON-отчёта',
    ).toHaveLength(0)
    expect(
      csvTaskIds(await getExecutionsReportCsv(operator.ctx, { from: since })),
      'актуальная ошибка исключает задание из CSV',
    ).not.toContain(taskId)

    // П12.4: владелец доставляет исправленный результат; актуальность не
    // меняется — последний полученный исход тот же.
    const correctedRelease = await releaseResults(owner, [corrected.resultId])
    expect(correctedRelease.deliveries[0]?.resultId).toBe(corrected.resultId)
    await waitFor(
      'callback исправленного результата сохранён',
      async () => {
        const rows = await getReceivedResults(taskId)
        return rows.length === 5 && rows[4].source === 'CALLBACK' ? rows : null
      },
      { timeoutMs: 30_000 },
    )
    expect(await getActualResultPointer(taskId)).toEqual({
      resultId: corrected.resultId,
      outcome: 'FAILURE',
    })

    // П12.5: оператор видит все пять сообщений в порядке получения (API
    // отсортирован по receive_sequence); каналы и исходы — точно.
    const inbound = await listOperatorResults(operator.ctx, taskId)
    expect(inbound, 'все сообщения видны оператору').toHaveLength(5)
    const receiveSeqs = inbound.map((entry) => entry.receiveSeq)
    expect(receiveSeqs, 'порядок выдачи — порядок получения').toEqual(
      [...receiveSeqs].sort((a, b) => a - b),
    )
    expect(new Set(receiveSeqs).size, 'последовательности получений уникальны').toBe(5)
    expect(inbound.map((entry) => entry.resultId)).toEqual([
      first.resultId,
      first.resultId,
      first.resultId,
      corrected.resultId,
      corrected.resultId,
    ])
    expect(inbound.map((entry) => entry.channel)).toEqual([
      'RECONCILIATION',
      'CALLBACK',
      'CALLBACK',
      'RECONCILIATION',
      'CALLBACK',
    ])
    expect(inbound.map((entry) => entry.outcome)).toEqual([
      'SUCCESS',
      'SUCCESS',
      'SUCCESS',
      'FAILURE',
      'FAILURE',
    ])
    expect(
      epochSeconds(inbound[4].occurredAt),
      'актуальный исход имеет более ранний occurred_at, чем первый',
    ).toBeLessThan(epochSeconds(inbound[0].occurredAt))

    // Карточка инициатора: зелёный приём сохранён, исход — понятная ошибка
    // исправленного результата без внутренних деталей.
    const details = await getJson<TaskDetails>(initiator.ctx, `/api/tasks/${taskId}`)
    expect(details.userStatus).toBe('DONE')
    expect(details.acceptance.confirmed).toBe(true)
    expect(details.actualResult.outcome).toBe('FAILURE')
    expect(details.actualResult.userMessage).toBe(correctedMessage)
    expect(details.actualResult.payload).toBeNull()
    expect(details.actualResult.userMessage).not.toMatch(/Exception|stackTrace|\bat (com|java|org)\./)

    // П12.6: прежние записи не изменились — получения и история основной БД
    // сохранили снапшот байт-в-байт, новые записи только добавлены.
    const receiptsFinal = await snapshotReceivedResultRows(taskId)
    expect(receiptsFinal, 'все пять получений сохранены').toHaveLength(5)
    expect(receiptsFinal.slice(0, 3), 'получения первичного результата неизменны').toEqual(
      receiptsSnapshot,
    )
    const historyFinal = await snapshotTaskHistoryRows(taskId)
    expect(historyFinal.length, 'история пополнена ровно двумя событиями получения').toBe(
      historySnapshot.length + 2,
    )
    expect(historyFinal.slice(0, historySnapshot.length), 'прежние события истории неизменны').toEqual(
      historySnapshot,
    )
    expect(await countHistoryEvents(taskId, 'RESULT_RECEIVED'), 'callback-получения в истории').toBe(3)
    expect(await countHistoryEvents(taskId, 'RESULT_RECOVERED'), 'восстановления сверкой в истории').toBe(2)

    // Журналы эмулятора независимы: каждая запись снапшота существует и не
    // изменена последующими доставками, новых записей реального обмена нет.
    await expectEmulatorJournalsPreserved(journalsSnapshot)

    // Одно бизнес-исполнение и одна операция доставки независимо от числа
    // получений; обмен завершён, дублей задания нет.
    const stats = await getEmulatorTaskStats(taskId)
    expect(stats.executions, 'число бизнес-исполнений осталось равным одному').toBe(1)
    expect(stats.operations, 'доставка задания была одной операцией').toBe(1)
    expect(stats.results, 'в журнале эмулятора ровно два результата').toBe(2)
    const externalTask = await getJson<ExternalTaskDetail>(owner, `/management/api/tasks/${taskId}`)
    expect(externalTask.executionsTotal).toBe(1)
    expect(externalTask.operationsTotal).toBe(1)
    expect((await getQueueRow(taskId))?.exchangeState).toBe('PROCESSING_COMPLETED')
    expect(await countTasksByTitle(title)).toBe(1)

    // П12.6: создание исправленного результата и каждая из трёх команд
    // доставки — отдельные записи внешнего аудита с автором и временем.
    const createdEntries = auditEntriesForResult(
      await listOwnerAudit(owner, { action: 'CORRECTED_RESULT_CREATED', since }),
      corrected.resultId,
    )
    expect(createdEntries, 'создание исправленного результата в аудите').toHaveLength(1)
    expect(createdEntries[0].actor).toBe('owner')
    expect(createdEntries[0].actorKind).toBe('USER')
    expect(epochSeconds(createdEntries[0].occurredAt)).toBeGreaterThanOrEqual(epochSeconds(since))

    const releasedEntries = (
      await listOwnerAudit(owner, { action: 'RESULTS_RELEASED', since })
    ).filter((entry) =>
      (entry.resultIds ?? []).some((id) => id === first.resultId || id === corrected.resultId),
    )
    expect(releasedEntries, 'три отдельные команды доставки в аудите').toHaveLength(3)
    expect(releasedEntries.map((entry) => entry.resultIds)).toEqual([
      [first.resultId],
      [first.resultId],
      [corrected.resultId],
    ])
    for (const entry of releasedEntries) {
      expect(entry.actor, 'автор каждой доставки — владелец').toBe('owner')
      expect(entry.actorKind).toBe('USER')
      expect(epochSeconds(entry.occurredAt)).toBeGreaterThanOrEqual(epochSeconds(since))
    }

    // Ручной пресет: автоматических доставок (SYSTEM) этих результатов нет.
    const automaticDeliveries = await listOwnerAudit(owner, { action: 'RESULT_DELIVERED', since })
    expect(auditEntriesForResult(automaticDeliveries, first.resultId)).toHaveLength(0)
    expect(auditEntriesForResult(automaticDeliveries, corrected.resultId)).toHaveLength(0)

    // Оператор видит создание исправленного результата через read-only прокси
    // основного backend — внешний аудит доступен внутреннему контуру.
    const proxyCreated = auditEntriesForResult(
      await listOperatorExternalAudit(operator.ctx, { action: 'CORRECTED_RESULT_CREATED', since }),
      corrected.resultId,
    )
    expect(proxyCreated, 'создание видно оператору через прокси').toHaveLength(1)
    expect(proxyCreated[0].actor).toBe('owner')
  } finally {
    await disposeAll([owner, initiator.ctx, operator.ctx])
  }
})
