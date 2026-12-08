import { ApiError, apiGet } from '../../api/client'
import type { components } from '../../api/schema'

export type ReconciliationStatus = components['schemas']['ReconciliationStatus']
export type DiscrepancyType = components['schemas']['DiscrepancyType']
export type ReconciliationDiscrepancy = components['schemas']['ReconciliationDiscrepancy']
export type ReconciliationRun = components['schemas']['ReconciliationRun']
export type ReconciliationRunPage = components['schemas']['ReconciliationRunPage']

/** Размер страницы истории запусков; совпадает с серверным default. */
export const RECONCILIATION_RUNS_PAGE_SIZE = 20

export type ReconciliationRunsSort = 'startedAt,desc' | 'startedAt,asc'

export interface ReconciliationRunsParams {
  sort: ReconciliationRunsSort
  /** Номер страницы, zero-based. */
  page: number
}

/**
 * История запусков сверки с курсором, числом прочитанных результатов и
 * расхождениями. Читают оператор и руководитель; ошибка чтения не подменяется
 * пустой историей.
 */
export function fetchReconciliationRuns(params: ReconciliationRunsParams): Promise<ReconciliationRunPage> {
  return apiGet('/api/operator/reconciliation/runs', {
    query: { sort: params.sort, page: params.page, size: RECONCILIATION_RUNS_PAGE_SIZE },
  })
}

/**
 * Последний запуск сверки — отдельная выборка первой страницы из одного
 * запуска, чтобы блок «Последний запуск» не зависел от страницы и сортировки
 * истории.
 */
export function fetchLastReconciliationRun(): Promise<ReconciliationRunPage> {
  return apiGet('/api/operator/reconciliation/runs', {
    query: { sort: 'startedAt,desc', page: 0, size: 1 },
  })
}

/**
 * Ручной запуск сверки вне расписания. Контракт сознательно обходится без
 * Idempotency-Key: параллельные запуски сериализуются на сервере курсорной
 * блокировкой (409 при занятой). Общий apiPostJson не подходит, потому что
 * успешный ответ операции — 202, поэтому запрос выполнен feature-local по тем
 * же правилам клиента: same-origin credentials, JSON и ApiError при сбоях.
 */
export async function runReconciliationNow(): Promise<ReconciliationRun> {
  let response: Response
  try {
    response = await fetch('/api/operator/reconciliation/run', {
      method: 'POST',
      headers: { Accept: 'application/json' },
      credentials: 'same-origin',
    })
  } catch (cause) {
    throw ApiError.network(cause)
  }
  if (!response.ok) {
    let body: unknown = null
    try {
      body = await response.json()
    } catch {
      body = null
    }
    throw ApiError.http(response.status, body)
  }
  return (await response.json()) as ReconciliationRun
}