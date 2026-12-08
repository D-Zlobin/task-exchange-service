import { apiGet, type ApiError } from '../../api/client'
import type { components } from '../../api/schema'

export type ScenarioPreset = components['schemas']['ScenarioPreset']
export type ExternalServiceState = components['schemas']['ExternalServiceState']
export type ExternalTaskStatus = components['schemas']['ExternalTaskStatus']
export type ExternalTaskListItem = components['schemas']['ExternalTaskListItem']
export type ExternalTaskPage = components['schemas']['ExternalTaskPage']
export type ExternalTaskDetails = components['schemas']['ExternalTaskDetails']
export type ExternalOperation = components['schemas']['ExternalOperation']
export type ExternalOperationPage = components['schemas']['ExternalOperationPage']
export type ExternalExecution = components['schemas']['ExternalExecution']
export type ExternalExecutionPage = components['schemas']['ExternalExecutionPage']
export type ExternalResultEntry = components['schemas']['ResultEntry']
export type ExternalResultsJournalPage = components['schemas']['ExternalResultsJournalPage']
export type DeliveryInfo = components['schemas']['DeliveryInfo']
export type DeliveryStatus = components['schemas']['DeliveryStatus']
export type ExternalAuditEntry = components['schemas']['ExternalAuditEntry']
export type ExternalAuditPage = components['schemas']['ExternalAuditPage']
export type OperationOutcome = components['schemas']['OperationOutcome']
export type ExecutionOutcome = components['schemas']['ExecutionOutcome']
export type ResultOutcome = components['schemas']['ResultOutcome']
export type ResultSource = components['schemas']['ResultSource']
export type AuditAction = components['schemas']['AuditAction']
export type AuditActorKind = components['schemas']['AuditActorKind']

/** Размер страницы реестров и журналов; совпадает с серверным default контракта. */
export const EXTERNAL_PAGE_SIZE = 20

/**
 * Контрактная ошибка чтения внешнего сервиса: основной backend вернул 502
 * `EXTERNAL_READ_ERROR`, потому что эмулятор недоступен или ответил сбоем.
 * Тело несёт `lastSuccessfulReadAt` (null до первого успешного чтения);
 * устаревшие данные и пустой журнал вместо неё не подставляются.
 */
export function isExternalReadError(error: ApiError | null): boolean {
  return error !== null && error.status === 502 && error.code === 'EXTERNAL_READ_ERROR'
}

/** Активный пресет и независимые счётчики эмулятора (проекция EmulatorStateView). */
export function fetchExternalServiceState(): Promise<ExternalServiceState> {
  return apiGet('/api/external-service/state')
}

export type ExternalTaskListSort = 'createdAt,desc' | 'createdAt,asc' | 'businessTaskId,asc'

export interface ExternalTaskListParams {
  /** Поиск по businessTaskId (частичное совпадение строкового представления UUID). */
  query: string
  /** Пустая строка — без фильтра по внешнему состоянию задания. */
  status: ExternalTaskStatus | ''
  sort: ExternalTaskListSort
  /** Номер страницы, zero-based. */
  page: number
}

/** Реестр внешних заданий эмулятора; ошибка чтения не подменяется пустым реестром. */
export function fetchExternalTaskList(params: ExternalTaskListParams): Promise<ExternalTaskPage> {
  return apiGet('/api/external-service/tasks', {
    query: {
      query: params.query || undefined,
      status: params.status || undefined,
      sort: params.sort,
      page: params.page,
      size: EXTERNAL_PAGE_SIZE,
    },
  })
}

/** Внешнее представление задания и независимый факт бизнес-исполнения. */
export function fetchExternalTaskDetails(businessTaskId: string): Promise<ExternalTaskDetails> {
  return apiGet('/api/external-service/tasks/{businessTaskId}', {
    pathParams: { businessTaskId },
  })
}

export type ExternalOperationsSort = 'receivedAt,desc' | 'receivedAt,asc' | 'operationId,asc'

export interface ExternalOperationsParams {
  /** UUID задания; пустая строка — без фильтра. */
  businessTaskId: string
  /** Пустая строка — без фильтра по исходу операции. */
  outcome: OperationOutcome | ''
  sort: ExternalOperationsSort
  page: number
}

/** Внешний журнал входящих операций: отдельная запись с operationId на каждую доставку. */
export function fetchExternalOperations(params: ExternalOperationsParams): Promise<ExternalOperationPage> {
  return apiGet('/api/external-service/operations', {
    query: {
      businessTaskId: params.businessTaskId || undefined,
      outcome: params.outcome || undefined,
      sort: params.sort,
      page: params.page,
      size: EXTERNAL_PAGE_SIZE,
    },
  })
}

export type ExternalExecutionsSort = 'occurredAt,desc' | 'occurredAt,asc' | 'executionId,asc'

export interface ExternalExecutionsParams {
  businessTaskId: string
  outcome: ExecutionOutcome | ''
  sort: ExternalExecutionsSort
  page: number
}

/** Независимый журнал бизнес-исполнений; счётчик ведёт эмулятор без основной БД. */
export function fetchExternalExecutions(params: ExternalExecutionsParams): Promise<ExternalExecutionPage> {
  return apiGet('/api/external-service/executions', {
    query: {
      businessTaskId: params.businessTaskId || undefined,
      outcome: params.outcome || undefined,
      sort: params.sort,
      page: params.page,
      size: EXTERNAL_PAGE_SIZE,
    },
  })
}

export type ExternalResultsSort = 'sequence,desc' | 'sequence,asc' | 'occurredAt,desc'

export interface ExternalResultsParams {
  businessTaskId: string
  outcome: ResultOutcome | ''
  source: ResultSource | ''
  deliveryStatus: DeliveryStatus | ''
  sort: ExternalResultsSort
  page: number
}

/** Журнал результатов и попыток их доставки, включая дубли и исправленные результаты. */
export function fetchExternalResults(params: ExternalResultsParams): Promise<ExternalResultsJournalPage> {
  return apiGet('/api/external-service/results', {
    query: {
      businessTaskId: params.businessTaskId || undefined,
      outcome: params.outcome || undefined,
      source: params.source || undefined,
      deliveryStatus: params.deliveryStatus || undefined,
      sort: params.sort,
      page: params.page,
      size: EXTERNAL_PAGE_SIZE,
    },
  })
}

export type ExternalAuditSort = 'occurredAt,desc' | 'occurredAt,asc' | 'auditId,desc'

export interface ExternalAuditParams {
  action: AuditAction | ''
  sort: ExternalAuditSort
  page: number
}

/** Внешний аудит действий владельца и автоматических доставок (SYSTEM). */
export function fetchExternalAudit(params: ExternalAuditParams): Promise<ExternalAuditPage> {
  return apiGet('/api/external-service/audit', {
    query: {
      action: params.action || undefined,
      sort: params.sort,
      page: params.page,
      size: EXTERNAL_PAGE_SIZE,
    },
  })
}
