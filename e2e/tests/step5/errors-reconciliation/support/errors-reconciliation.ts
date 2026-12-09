import { expect, type APIRequestContext } from '@playwright/test'
import { getJson, sendJson, type TaskDetails } from '../../../support/api'
import { MAIN_UI_URL, type TrackedPage } from '../../../support/browser'
import { queryScalar } from '../../../support/db'
import {
  createTask,
  getEmulatorResultDelivery,
  getLastRunFinishedAt,
  getReceivedResults,
  waitFor,
  waitForOperatorTask,
  type EmulatorResultDelivery,
  type ReconciliationRunView,
} from '../../../support/delivery'
import type { InboundErrorClass, Paged } from '../../../security/support/security'

/**
 * Package-helpers WP-05-06 (объединённый сценарий П09+П13): чтение истории
 * запусков сверки через API, ручной запуск сверки с повтором при занятой
 * курсорной блокировке, детерминированное создание задания «результат ещё не
 * получен» при MANUAL_RESULT_DELIVERY и UI-проверки экрана сверки оператора.
 * Общие helpers (support/api, support/db, support/delivery, support/browser,
 * security/support/security) переиспользуются без изменений; здесь — только
 * специфика пакета. Бизнес-состояние меняется исключительно через реальные
 * API; SQL — только SELECT для независимой верификации.
 */

// ---------------------------------------------------------------------------
// История запусков сверки (GET /api/operator/reconciliation/runs)
// ---------------------------------------------------------------------------

export interface ReconciliationRunsQuery {
  sort?: 'startedAt,desc' | 'startedAt,asc'
  page?: number
  size?: number
}

/** Страница истории запусков сверки с расхождениями (оператор/руководитель). */
export async function listReconciliationRuns(
  ctx: APIRequestContext,
  query: ReconciliationRunsQuery = {},
): Promise<Paged<ReconciliationRunView>> {
  const params = new URLSearchParams()
  params.set('sort', query.sort ?? 'startedAt,desc')
  params.set('page', String(query.page ?? 0))
  params.set('size', String(query.size ?? 100))
  return getJson<Paged<ReconciliationRunView>>(ctx, `/api/operator/reconciliation/runs?${params}`)
}

/**
 * Запуск сверки по runId среди свежих (первая страница в порядке убывания
 * startedAt); null, если запуск не найден. Вызывать сразу после нужного
 * запуска: на изолированном контуре плановые запуски идут каждые ~5 с, и
 * страница из 100 покрывает несколько минут истории.
 */
export async function findReconciliationRun(
  ctx: APIRequestContext,
  runId: string,
): Promise<ReconciliationRunView | null> {
  const page = await listReconciliationRuns(ctx, { size: 100 })
  return page.content.find((run) => run.runId === runId) ?? null
}

/**
 * Ручной запуск сверки оператором с повтором при конфликте курсорной
 * блокировки (409): плановый запуск держит блокировку доли секунды, поэтому
 * серия коротких повторов детерминированно дожидается собственного запуска.
 */
export async function runManualReconciliationRetry(
  operator: APIRequestContext,
  maxAttempts = 6,
): Promise<ReconciliationRunView> {
  for (let attempt = 0; attempt < maxAttempts; attempt++) {
    const result = await sendJson(operator, 'POST', '/api/operator/reconciliation/run')
    if (result.status === 202) return result.body as ReconciliationRunView
    expect(result.status, `ручная сверка → ${result.status} (${result.raw})`).toBe(409)
    await new Promise((resolve) => setTimeout(resolve, 1_000))
  }
  throw new Error(`Ручной запуск сверки не выполнен за ${maxAttempts} попыток: постоянный 409`)
}

/** Ждёт завершения нового планового запуска сверки после baseline (epoch, секунды). */
export async function waitFreshScheduledRun(
  baseline: number | null,
  timeoutMs = 20_000,
): Promise<number> {
  return waitFor(
    'новый плановый запуск сверки',
    async () => {
      const latest = await getLastRunFinishedAt('SCHEDULED')
      return latest !== null && (baseline === null || latest > baseline) ? latest : null
    },
    { timeoutMs, intervalMs: 200 },
  )
}

// ---------------------------------------------------------------------------
// Задание MANUAL_RESULT_DELIVERY без полученного результата (П13.1–2)
// ---------------------------------------------------------------------------

export interface TaskWithoutInboundResult {
  task: TaskDetails
  delivery: EmulatorResultDelivery
}

/**
 * Создаёт задание при активном MANUAL_RESULT_DELIVERY и подтверждает, что
 * основное приложение ещё не получило результат: создание синхронизировано с
 * только что завершившимся плановым запуском сверки (следующий тик ~через 5 с),
 * поэтому проверка пустого списка получений детерминирована, а не гонка.
 * Мгновение «принято, результата нет» недетерминированно само по себе (см.
 * delivery-resilience.spec.ts, тест 9), поэтому если тик всё же успел
 * восстановить результат (медленная среда), попытка повторяется с новым
 * заданием — до maxAttempts раз, каждое с уникальным названием прогона.
 */
export async function createTaskAheadOfReconciliation(
  initiator: APIRequestContext,
  operator: APIRequestContext,
  title: string,
  description: string,
  maxAttempts = 3,
): Promise<TaskWithoutInboundResult> {
  for (let attempt = 0; attempt < maxAttempts; attempt++) {
    const baseline = await getLastRunFinishedAt('SCHEDULED')
    await waitFreshScheduledRun(baseline)
    const task = await createTask(initiator, `${title} [${attempt}]`, description)
    await waitForOperatorTask(
      operator,
      task.businessTaskId,
      'приём подтверждён',
      (current) => current.acceptConfirmed,
      30_000,
    )
    const delivery = await waitFor(
      `результат ${task.businessTaskId} сохранён эмулятором`,
      async () => getEmulatorResultDelivery(task.businessTaskId),
      { timeoutMs: 15_000 },
    )
    const receipts = await getReceivedResults(task.businessTaskId)
    if (receipts.length === 0) {
      return { task, delivery }
    }
    // Плановая сверка успела восстановить результат первой — попытка заново.
  }
  throw new Error(
    `Состояние «результат ещё не получен» не зафиксировано за ${maxAttempts} попыток: ` +
      'плановая сверка стабильно опережает проверку',
  )
}

// ---------------------------------------------------------------------------
// Реестр входящих ошибок: независимая SQL-верификация (только SELECT)
// ---------------------------------------------------------------------------

/** Публичный id новейшей записи реестра заданного класса; null, если записей нет. */
export async function newestInboundErrorId(errorClass: InboundErrorClass): Promise<string | null> {
  return queryScalar(
    'main-db',
    `SELECT public_id FROM inbound_errors WHERE error_class = '${errorClass}' ORDER BY id DESC LIMIT 1`,
  )
}

// ---------------------------------------------------------------------------
// Экран сверки оператора (основной SPA)
// ---------------------------------------------------------------------------

/** Открывает экран сверки и ждёт его заголовок. */
export async function openReconciliationPage(tracked: TrackedPage): Promise<void> {
  await tracked.page.goto(new URL('/reconciliation', MAIN_UI_URL).toString())
  await expect(
    tracked.page.getByRole('heading', { level: 1, name: 'Сверка результатов' }),
  ).toBeVisible()
}

/**
 * Ждёт на первой странице истории запусков (сортировка по умолчанию —
 * сначала новые) запись с расхождением по заданию, перечитывая страницу, и
 * проверяет отображение расхождения: подпись типа, ссылки на задание и
 * результат и диагностику восстановления. Запуск с расхождением остаётся на
 * первой странице ~100 с (20 запусков × ~5 с), поэтому проверка устойчива к
 * фоновым плановым запускам. Селектор `:scope > li` выбирает только элементы
 * верхнего уровня истории: вложенные li списка расхождений внутри записи
 * запуска также содержат идентификаторы и без него дают ложное совпадение.
 */
export async function expectHistoryShowsDiscrepancy(
  tracked: TrackedPage,
  businessTaskId: string,
  resultId: string,
  timeoutMs = 60_000,
): Promise<void> {
  const list = tracked.page.getByRole('list', { name: 'Запуски сверки' })
  await waitFor(
    `расхождение по заданию ${businessTaskId} на первой странице истории сверок`,
    async () => {
      await tracked.page.reload()
      const items = list.locator(':scope > li', { hasText: businessTaskId })
      return (await items.count()) === 1 ? items.first() : null
    },
    { timeoutMs, intervalMs: 1_000 },
  )
  const item = list.locator(':scope > li', { hasText: businessTaskId }).first()
  await expect(item).toContainText('Результат эмулятора не записан основным приложением')
  await expect(item).toContainText(`Результат ${resultId}`)
  await expect(item).toContainText('восстановлен этим запуском сверки')
}

/**
 * Запускает сверку кнопкой UI и ждёт строку завершения; конфликт с плановым
 * запуском (409 → alert вместо строки) повторяется следующим кликом.
 */
export async function runReconciliationThroughUi(tracked: TrackedPage): Promise<void> {
  const statusLine = tracked.page.getByRole('status').filter({ hasText: 'Запуск от' })
  for (let attempt = 0; attempt < 4; attempt++) {
    await tracked.page.getByRole('button', { name: 'Запустить сверку' }).click()
    const completed = await statusLine
      .waitFor({ state: 'visible', timeout: 20_000 })
      .then(() => true)
      .catch(() => false)
    if (completed) return
    await tracked.page.waitForTimeout(2_000)
  }
  await expect(statusLine, 'ручной запуск сверки через UI завершился').toBeVisible()
}
