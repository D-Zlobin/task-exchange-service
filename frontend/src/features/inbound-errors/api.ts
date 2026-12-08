import { apiGet, apiPostJson } from '../../api/client'
import type { components } from '../../api/schema'

export type InboundErrorStatus = components['schemas']['InboundErrorStatus']
export type InboundErrorClass = components['schemas']['InboundErrorClass']
export type InboundErrorHistoryAction = components['schemas']['InboundErrorHistoryAction']
export type InboundErrorListItem = components['schemas']['InboundErrorListItem']
export type InboundErrorPage = components['schemas']['InboundErrorPage']
export type InboundErrorDetails = components['schemas']['InboundErrorDetails']
export type ResolveInboundErrorRequest = components['schemas']['ResolveInboundErrorRequest']

/** Размер страницы реестра; совпадает с серверным default контракта. */
export const INBOUND_ERROR_LIST_PAGE_SIZE = 20

export type InboundErrorListSort = 'receivedAt,desc' | 'receivedAt,asc'

export interface InboundErrorListParams {
  /** Пустая строка — без фильтра по состоянию ошибки. */
  status: InboundErrorStatus | ''
  /** Пустая строка — без фильтра по классу ошибки. */
  errorClass: InboundErrorClass | ''
  /** UUID задания; пустая строка — без фильтра. */
  businessTaskId: string
  /** Поисковая строка по доступным идентификаторам и диагностике. */
  query: string
  sort: InboundErrorListSort
  /** Номер страницы, zero-based. */
  page: number
}

/**
 * Общий реестр входящих ошибок оператора и руководителя, включая сообщения
 * без определённого `businessTaskId`. Секреты и заголовки аутентификации
 * сервер не сохраняет и не возвращает; клиент не подменяет ошибку чтения
 * пустым реестром.
 */
export function fetchInboundErrorList(params: InboundErrorListParams): Promise<InboundErrorPage> {
  return apiGet('/api/operator/inbound-errors', {
    query: {
      status: params.status || undefined,
      errorClass: params.errorClass || undefined,
      businessTaskId: params.businessTaskId || undefined,
      query: params.query || undefined,
      sort: params.sort,
      page: params.page,
      size: INBOUND_ERROR_LIST_PAGE_SIZE,
    },
  })
}

/**
 * Карточка входящей ошибки: очищенный payload, диагностика и история
 * обработки. Технические секреты и заголовки аутентификации контрактом не
 * возвращаются, поэтому UI не имеет доступа к ним и не отображает их.
 */
export function fetchInboundErrorDetails(errorId: string): Promise<InboundErrorDetails> {
  return apiGet('/api/operator/inbound-errors/{id}', { pathParams: { id: errorId } })
}

/**
 * Новый ключ идемпотентности намеренного действия оператора. Пока исход
 * предыдущей попытки не подтверждён, UI переиспользует её ключ; подтверждённое
 * действие завершает ключ, и следующее намеренное действие получает новый.
 */
export function newInboundErrorActionKey(): string {
  return crypto.randomUUID()
}

/**
 * Повторная обработка сохранённого сообщения после устранения причины.
 * Тело запроса отсутствует по контракту; сервер обрабатывает сохранённый
 * payload, при успехе автоматически закрывает ошибку и связывает её с
 * заданием. Повтор с тем же ключом не создаёт вторую попытку.
 */
export function reprocessInboundError(
  errorId: string,
  idempotencyKey: string,
): Promise<InboundErrorDetails> {
  return apiPostJson('/api/operator/inbound-errors/{id}/reprocess', undefined, {
    pathParams: { id: errorId },
    headers: { 'Idempotency-Key': idempotencyKey },
  })
}

/**
 * Ручное разрешение открытой ошибки с обязательной причиной. Повтор с тем же
 * ключом возвращает исходный результат; повторное разрешение с той же
 * причиной не создаёт новое событие, другая причина после разрешения
 * отклоняется сервером конфликтом 409.
 */
export function resolveInboundError(
  errorId: string,
  idempotencyKey: string,
  reason: string,
): Promise<InboundErrorDetails> {
  const body: ResolveInboundErrorRequest = { reason }
  return apiPostJson('/api/operator/inbound-errors/{id}/resolve', body, {
    pathParams: { id: errorId },
    headers: { 'Idempotency-Key': idempotencyKey },
  })
}

export interface InboundErrorActionAvailability {
  allowed: boolean
  /** Объяснение недоступности состоянием ошибки; null, когда действие разрешено. */
  explanation: string | null
}

const REPROCESS_RESOLVED_EXPLANATION =
  'Повторная обработка недоступна: ошибка уже решена.'
const REPROCESS_UNAUTHENTICATED_EXPLANATION =
  'Повторная обработка запрещена: сообщение не прошло техническую аутентификацию, и обработать его в обход проверки нельзя. Его можно только просмотреть и закрыть с причиной; внешний сервис должен отправить корректно аутентифицированное сообщение заново.'
const RESOLVE_RESOLVED_EXPLANATION =
  'Ошибка уже отмечена решённой; повторное разрешение не требуется.'

/**
 * Серверная матрица повторной обработки: разрешена только для открытой
 * ошибки с `reprocessable=true`; неаутентифицированное сообщение нельзя
 * обработать в обход проверки. UI зеркалит матрицу для объяснения
 * недоступности; окончательное решение принимает сервер (409 при гонке).
 */
export function reprocessAvailability(error: InboundErrorDetails): InboundErrorActionAvailability {
  if (error.status === 'RESOLVED') {
    return { allowed: false, explanation: REPROCESS_RESOLVED_EXPLANATION }
  }
  if (!error.reprocessable) {
    return { allowed: false, explanation: REPROCESS_UNAUTHENTICATED_EXPLANATION }
  }
  return { allowed: true, explanation: null }
}

/**
 * Серверная матрица ручного разрешения: открытая ошибка закрывается с
 * обязательной причиной; уже решённая ошибка не требует повторного решения.
 */
export function resolveAvailability(error: InboundErrorDetails): InboundErrorActionAvailability {
  if (error.status === 'RESOLVED') {
    return { allowed: false, explanation: RESOLVE_RESOLVED_EXPLANATION }
  }
  return { allowed: true, explanation: null }
}
