import type { components } from './schema'

export type ScenarioPreset = components['schemas']['ScenarioPreset']
export type ExternalTaskStatus = components['schemas']['ExternalTaskStatus']
export type OperationOutcome = components['schemas']['OperationOutcome']
export type ExecutionOutcome = components['schemas']['ExecutionOutcome']
export type ResultOutcome = components['schemas']['ResultOutcome']
export type ResultSource = components['schemas']['ResultSource']
export type DeliveryStatus = components['schemas']['DeliveryStatus']
export type AuditAction = components['schemas']['AuditAction']
export type AuditActorKind = components['schemas']['AuditActorKind']

export type EmulatorStateView = components['schemas']['EmulatorStateView']
export type ExternalTaskSummary = components['schemas']['ExternalTaskSummary']
export type ExternalTaskDetail = components['schemas']['ExternalTaskDetail']
export type ExternalOperationEntry = components['schemas']['ExternalOperationEntry']
export type ExecutionEntry = components['schemas']['ExecutionEntry']
export type ResultEntry = components['schemas']['ResultEntry']
export type AuditEntry = components['schemas']['AuditEntry']
export type ExternalTasksPage = components['schemas']['ExternalTasksPage']
export type ExternalOperationsPage = components['schemas']['ExternalOperationsPage']
export type ExternalExecutionsPage = components['schemas']['ExternalExecutionsPage']
export type ExternalResultsPage = components['schemas']['ExternalResultsPage']
export type ExternalAuditPage = components['schemas']['ExternalAuditPage']
export type ReleaseResultsResponse = components['schemas']['ReleaseResultsResponse']
export type ReleaseDelivery = ReleaseResultsResponse['deliveries'][number]
export type CreatedResultView = components['schemas']['CreatedResultView']
export type ErrorResponse = components['schemas']['ErrorResponse']
export type OwnerLoginRequest = components['schemas']['OwnerLoginRequest']
export type OwnerView = components['schemas']['OwnerView']

export type FieldError = { field: string; message: string }

/**
 * Клиент строго ограничен управляющим API консоли владельца эмулятора.
 * Все запросы идут с префиксом /management/api/; обращений к /api/
 * основного приложения не выполняется ни при каких входных данных.
 */
export const MANAGEMENT_API_PREFIX = '/management/api'

export class ManagementApiError extends Error {
  readonly status: number
  readonly code: string
  readonly path: string
  readonly fieldErrors: FieldError[]

  constructor(init: { status: number; code: string; message: string; path: string; fieldErrors?: FieldError[] }) {
    super(init.message)
    this.name = 'ManagementApiError'
    this.status = init.status
    this.code = init.code
    this.path = init.path
    this.fieldErrors = init.fieldErrors ?? []
  }
}

export class ManagementNetworkError extends Error {
  constructor(message: string, options?: { cause?: unknown }) {
    super(message, options)
    this.name = 'ManagementNetworkError'
  }
}

export type QueryParams = Record<string, string | number | boolean | null | undefined>

export function managementUrl(path: string, query?: QueryParams): string {
  const relative = path.replace(/^\/+/, '')
  const url = `${MANAGEMENT_API_PREFIX}/${relative}`
  const search = new URLSearchParams()
  for (const [key, value] of Object.entries(query ?? {})) {
    if (value === null || value === undefined) continue
    search.set(key, String(value))
  }
  const queryString = search.toString()
  return queryString ? `${url}?${queryString}` : url
}

function toManagementApiError(status: number, url: string, body: unknown): ManagementApiError {
  const record = (body ?? {}) as Record<string, unknown>
  const message =
    typeof record.message === 'string' && record.message.length > 0
      ? record.message
      : `Запрос завершился с HTTP ${status}`
  const code = typeof record.code === 'string' && record.code.length > 0 ? record.code : 'UNKNOWN'
  const path = typeof record.path === 'string' && record.path.length > 0 ? record.path : url
  const rawFieldErrors = Array.isArray(record.fieldErrors) ? record.fieldErrors : []
  const fieldErrors = rawFieldErrors
    .filter(
      (item): item is Record<string, unknown> =>
        typeof item === 'object' && item !== null && 'field' in item && 'message' in item,
    )
    .map((item) => ({ field: String(item.field), message: String(item.message) }))
  return new ManagementApiError({ status, code, message, path, fieldErrors })
}

export type ManagementRequestOptions = {
  method?: 'GET' | 'POST' | 'PUT'
  body?: unknown
  query?: QueryParams
  headers?: Record<string, string>
  signal?: AbortSignal
}

/**
 * Отмена fetch через AbortController пробрасывается наружу как есть, чтобы
 * вызывающий код мог отличить её от реального сетевого сбоя.
 */
export function isAbortError(error: unknown): boolean {
  return (
    typeof error === 'object' &&
    error !== null &&
    'name' in error &&
    (error as { name?: unknown }).name === 'AbortError'
  )
}

async function managementRequest<T>(path: string, options: ManagementRequestOptions = {}): Promise<T> {
  const url = managementUrl(path, options.query)
  const headers: Record<string, string> = { Accept: 'application/json', ...options.headers }
  if (options.body !== undefined) {
    headers['Content-Type'] = 'application/json'
  }
  let response: Response
  try {
    response = await fetch(url, {
      method: options.method ?? 'GET',
      credentials: 'same-origin',
      headers,
      body: options.body === undefined ? undefined : JSON.stringify(options.body),
      signal: options.signal,
    })
  } catch (cause) {
    if (isAbortError(cause)) throw cause
    throw new ManagementNetworkError(`Сетевой сбой: не удалось обратиться к ${url}`, { cause })
  }
  if (response.status === 204) {
    return undefined as T
  }
  const text = await response.text()
  let body: unknown = null
  if (text.length > 0) {
    try {
      body = JSON.parse(text)
    } catch {
      body = null
    }
  }
  if (!response.ok) {
    throw toManagementApiError(response.status, url, body)
  }
  return body as T
}

export type PageRequest = {
  page?: number
  size?: number
  sort?: string
}

/**
 * Тело создания исправленного результата (контракт CreateCorrectedResultRequest).
 * payload — произвольный JSON-объект успешного результата (обязателен ровно для
 * SUCCESS), errorMessage — понятное сообщение об ошибке (обязательно ровно для
 * FAILURE), occurredAt — явный UTC date-time, который может быть раньше
 * предыдущего сообщения. Сгенерированный тип схемы описывает payload как
 * Record<string, never>, поэтому клиент принимает фактический JSON-объект.
 */
export type CreateCorrectedResultInput =
  | { outcome: 'SUCCESS'; payload: Record<string, unknown>; occurredAt: string }
  | { outcome: 'FAILURE'; errorMessage: string; occurredAt: string }

export const DEFAULT_SORT = {
  tasks: 'createdAt,desc',
  operations: 'receivedAt,desc',
  executions: 'occurredAt,desc',
  results: 'sequence,desc',
  audit: 'occurredAt,desc',
} as const

export const managementApi = {
  getMe: () => managementRequest<OwnerView>('/me'),

  login: (credentials: OwnerLoginRequest) =>
    managementRequest<OwnerView>('/auth/login', { method: 'POST', body: credentials }),

  logout: () => managementRequest<void>('/auth/logout', { method: 'POST' }),

  getState: () => managementRequest<EmulatorStateView>('/state'),

  setScenario: (scenario: ScenarioPreset) =>
    managementRequest<EmulatorStateView>('/scenario', { method: 'PUT', body: { scenario } }),

  listTasks: (params: PageRequest & { query?: string; status?: ExternalTaskStatus } = {}) =>
    managementRequest<ExternalTasksPage>('/tasks', { query: params }),

  getTask: (businessTaskId: string) =>
    managementRequest<ExternalTaskDetail>(`/tasks/${encodeURIComponent(businessTaskId)}`),

  listOperations: (
    params: PageRequest & { businessTaskId?: string; outcome?: OperationOutcome } = {},
  ) => managementRequest<ExternalOperationsPage>('/operations', { query: params }),

  listExecutions: (
    params: PageRequest & { businessTaskId?: string; outcome?: ExecutionOutcome } = {},
  ) => managementRequest<ExternalExecutionsPage>('/executions', { query: params }),

  listResults: (
    params: PageRequest & {
      businessTaskId?: string
      outcome?: ResultOutcome
      source?: ResultSource
      deliveryStatus?: DeliveryStatus
    } = {},
  ) => managementRequest<ExternalResultsPage>('/results', { query: params }),

  listAudit: (params: PageRequest & { action?: AuditAction } = {}) =>
    managementRequest<ExternalAuditPage>('/audit', { query: params }),

  /**
   * Ручная доставка выбранных результатов строго в заданном порядке.
   * Каждая новая намеренная команда передаёт новый Idempotency-Key; повтор
   * незавершённой команды — прежний ключ (контракт
   * POST /management/api/results/release).
   */
  releaseResults: (resultIds: string[], idempotencyKey: string, options: { signal?: AbortSignal } = {}) =>
    managementRequest<ReleaseResultsResponse>('/results/release', {
      method: 'POST',
      body: { resultIds },
      headers: { 'Idempotency-Key': idempotencyKey },
      signal: options.signal,
    }),

  /**
   * Создание исправленного результата для задания с завершённым бизнес-
   * исполнением (контракт POST /management/api/tasks/{businessTaskId}/results):
   * новая запись с новым resultId без изменения прежних результатов, журнала
   * исполнений и без увеличения счётчика бизнес-исполнений. Каждая новая
   * намеренная команда передаёт новый Idempotency-Key; повтор той же
   * незавершённой команды — прежний ключ, поэтому двойной клик не создаёт
   * второй результат.
   */
  createCorrectedResult: (
    businessTaskId: string,
    body: CreateCorrectedResultInput,
    idempotencyKey: string,
    options: { signal?: AbortSignal } = {},
  ) =>
    managementRequest<CreatedResultView>(`/tasks/${encodeURIComponent(businessTaskId)}/results`, {
      method: 'POST',
      body,
      headers: { 'Idempotency-Key': idempotencyKey },
      signal: options.signal,
    }),
}
