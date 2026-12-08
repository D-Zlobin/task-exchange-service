import { ApiError, apiGet } from '../../api/client'
import type { components } from '../../api/schema'

export type ExecutionReportItem = components['schemas']['ExecutionReportItem']
export type ExecutionReportPage = components['schemas']['ExecutionReportPage']

/** Размер страницы отчёта; совпадает с серверным default. */
export const EXECUTION_REPORT_PAGE_SIZE = 20

/**
 * Область отчёта: mine — только собственные задания инициатора, all — общий
 * отчёт оператора и руководителя. Инициатору сервер принудительно применяет
 * mine независимо от переданного значения.
 */
export type ExecutionReportScope = 'mine' | 'all'

/**
 * Фильтры отчёта, общие для JSON-страницы и CSV-выгрузки: область, период и
 * (только для общего отчёта) инициатор. Пустые строки означают отсутствие
 * фильтра и в запрос не отправляются.
 */
export interface ExecutionReportFilter {
  scope: ExecutionReportScope
  /** Логин инициатора; применяется только при scope=all. */
  initiator: string
  /** Нижняя граница периода, UTC ISO из контракта; пустая строка — без фильтра. */
  from: string
  /** Верхняя граница периода, UTC ISO из контракта; пустая строка — без фильтра. */
  to: string
}

export interface ExecutionReportParams extends ExecutionReportFilter {
  /** Номер страницы, zero-based. */
  page: number
}

/**
 * Отчёт фактического успеха. Включает только задания с актуальным
 * подтверждённым успешным фактическим результатом; приём и ручное закрытие
 * успехом не являются. Инициатор всегда получает scope=mine без фильтра по
 * инициатору — клиент не отправляет его даже при подставленном адресе.
 */
export function fetchExecutionReport(params: ExecutionReportParams): Promise<ExecutionReportPage> {
  return apiGet('/api/reports/executions', {
    query: {
      scope: params.scope,
      initiator: params.scope === 'all' ? params.initiator || undefined : undefined,
      from: params.from || undefined,
      to: params.to || undefined,
      page: params.page,
      size: EXECUTION_REPORT_PAGE_SIZE,
    },
  })
}

export interface CsvDownload {
  blob: Blob
  filename: string
}

export const CSV_FALLBACK_FILENAME = 'executions-report.csv'

const CSV_PATH = '/api/reports/executions.csv'

/** Query CSV-выгрузки: те же область и фильтры, что у JSON-отчёта, без пагинации. */
function csvUrl(filter: ExecutionReportFilter): string {
  const search = new URLSearchParams()
  search.set('scope', filter.scope)
  if (filter.scope === 'all' && filter.initiator) {
    search.set('initiator', filter.initiator)
  }
  if (filter.from) {
    search.set('from', filter.from)
  }
  if (filter.to) {
    search.set('to', filter.to)
  }
  return `${CSV_PATH}?${search.toString()}`
}

/**
 * Имя файла из Content-Disposition: сначала RFC 5987 `filename*=UTF-8''…`,
 * затем quoted/plain `filename`; без заголовка — запасное имя.
 */
export function csvFilename(contentDisposition: string | null): string {
  if (!contentDisposition) {
    return CSV_FALLBACK_FILENAME
  }
  const encoded = /filename\*=UTF-8''([^;]+)/i.exec(contentDisposition)
  if (encoded) {
    try {
      return decodeURIComponent(encoded[1].trim())
    } catch {
      return CSV_FALLBACK_FILENAME
    }
  }
  const quoted = /filename="([^"]+)"/i.exec(contentDisposition)
  if (quoted) {
    return quoted[1]
  }
  const plain = /filename=([^;]+)/i.exec(contentDisposition)
  if (plain) {
    return plain[1].trim()
  }
  return CSV_FALLBACK_FILENAME
}

/**
 * CSV-выгрузка того же отчёта с теми же фильтрами (GET
 * /api/reports/executions.csv). Общий apiGet не подходит: ответ — text/csv с
 * Blob, поэтому запрос выполнен feature-local по правилам клиента. Ошибки
 * чтения приходят JSON ErrorResponse и превращаются в ApiError, чтобы UI
 * отличал сбой экспорта от сбоя чтения отчёта.
 */
export async function fetchExecutionReportCsv(filter: ExecutionReportFilter): Promise<CsvDownload> {
  let response: Response
  try {
    response = await fetch(csvUrl(filter), {
      method: 'GET',
      headers: { Accept: 'text/csv' },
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
  const blob = await response.blob()
  return { blob, filename: csvFilename(response.headers.get('Content-Disposition')) }
}