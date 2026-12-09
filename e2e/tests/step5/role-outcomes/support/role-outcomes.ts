import { type BrowserContext } from '@playwright/test'
import { readJson, type JsonResult } from '../../../support/api'
import { queryScalar } from '../../../support/db'

/**
 * Package-helpers пакета WP-05-04 (объединённый регресс П02/П03/П05/П08/П10/П11,
 * docs/plan/steps/05-end-to-end-integration-and-independence.md): JSON-запросы
 * через cookie-jar реальной браузерной сессии роли и независимые SELECT-счётчики
 * сводной панели из основной PostgreSQL. Бизнес-состояние здесь не изменяется;
 * общие helpers (support/api, support/db, support/delivery и support-каталоги
 * соседних пакетов) переиспользуются без изменений.
 */

/**
 * JSON-запрос через cookie-jar реального браузерного контекста: доказывает,
 * что разрешения и запреты роли действуют для той же серверной сессии,
 * которую установил настоящий UI-вход, а не только для специально собранных
 * API-контекстов (П02.8). Cookies подставляются контекстом браузера по
 * домену запрошенного URL; статус не проверяется — используйте expectApiError.
 */
export async function browserSendJson(
  browserContext: BrowserContext,
  method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE',
  url: string,
  options: { data?: unknown; headers?: Record<string, string> } = {},
): Promise<JsonResult> {
  const response = await browserContext.request.fetch(url, {
    method,
    headers: {
      Accept: 'application/json',
      ...(options.data !== undefined ? { 'Content-Type': 'application/json' } : {}),
      ...options.headers,
    },
    data: options.data !== undefined ? JSON.stringify(options.data) : undefined,
  })
  return readJson(response)
}

/**
 * Независимые счётчики сводной панели из основной БД (семантика
 * DashboardRepository: ожидание — очередь PENDING_SEND/PENDING_RETRY/
 * PENDING_RESULT, действие — ACTION_REQUIRED, закрытие — manual_closures,
 * ошибка исполнения — актуальный результат FAILURE). succeededTasks сюда
 * не входит: он сверяется с размером отчёта фактического успеха (общий
 * контракт ActualSuccessQuery). Только SELECT, состояние не изменяется.
 */
export interface DashboardDbCounts {
  totalTasks: number
  pendingTasks: number
  actionRequiredTasks: number
  manuallyClosedTasks: number
  executionErrorTasks: number
}

export async function getDashboardCountsFromDb(): Promise<DashboardDbCounts> {
  const scalar = await queryScalar(
    'main-db',
    `SELECT (SELECT count(*) FROM tasks) || '|' ||
            (SELECT count(*) FROM delivery_queue q JOIN tasks t ON t.business_task_id = q.business_task_id
             WHERE q.exchange_state IN ('PENDING_SEND', 'PENDING_RETRY', 'PENDING_RESULT')) || '|' ||
            (SELECT count(*) FROM delivery_queue q JOIN tasks t ON t.business_task_id = q.business_task_id
             WHERE q.exchange_state = 'ACTION_REQUIRED') || '|' ||
            (SELECT count(*) FROM manual_closures mc JOIN tasks t ON t.business_task_id = mc.business_task_id) || '|' ||
            (SELECT count(*) FROM tasks t JOIN received_results lr ON lr.id = t.latest_received_result_id
             WHERE lr.outcome = 'FAILURE')`,
  )
  if (scalar === null) throw new Error('Не удалось прочитать счётчики сводной панели из основной БД')
  const [totalTasks, pendingTasks, actionRequiredTasks, manuallyClosedTasks, executionErrorTasks] =
    scalar.split('|').map(Number)
  return { totalTasks, pendingTasks, actionRequiredTasks, manuallyClosedTasks, executionErrorTasks }
}