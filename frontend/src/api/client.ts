import type { paths } from './schema'
import type { ErrorResponse, ExternalReadErrorResponse, QueryParams } from './types'

export const API_ROOT = '/api'

export type ApiErrorKind = 'http' | 'network'

/**
 * Единая ошибка API для UI. Серверные сбои несут тело ErrorResponse из
 * контракта (code, message, path, timestamp, fieldErrors); сетевой сбой не
 * имеет тела и помечается kind = 'network', чтобы UI не подменял его
 * пустыми данными.
 */
export class ApiError extends Error {
  readonly kind: ApiErrorKind
  readonly status: number | null
  readonly code: string | null
  readonly path: string | null
  readonly timestamp: string | null
  readonly fieldErrors: ErrorResponse['fieldErrors']
  readonly lastSuccessfulReadAt: string | null
  readonly networkCause: unknown

  private constructor(
    kind: ApiErrorKind,
    message: string,
    init: {
      status?: number | null
      code?: string | null
      path?: string | null
      timestamp?: string | null
      fieldErrors?: ErrorResponse['fieldErrors']
      lastSuccessfulReadAt?: string | null
      networkCause?: unknown
    } = {},
  ) {
    super(message)
    this.name = 'ApiError'
    this.kind = kind
    this.status = init.status ?? null
    this.code = init.code ?? null
    this.path = init.path ?? null
    this.timestamp = init.timestamp ?? null
    this.fieldErrors = init.fieldErrors ?? undefined
    this.lastSuccessfulReadAt = init.lastSuccessfulReadAt ?? null
    this.networkCause = init.networkCause ?? undefined
  }

  static http(status: number, body: unknown): ApiError {
    const response =
      typeof body === 'object' && body !== null && 'code' in body && 'message' in body
        ? (body as Partial<ErrorResponse & ExternalReadErrorResponse>)
        : null
    return new ApiError('http', response?.message ?? `Ошибка сервера (HTTP ${status})`, {
      status,
      code: response?.code ?? null,
      path: response?.path ?? null,
      timestamp: response?.timestamp ?? null,
      fieldErrors: response?.fieldErrors ?? undefined,
      lastSuccessfulReadAt:
        response && 'lastSuccessfulReadAt' in response ? (response.lastSuccessfulReadAt ?? null) : null,
    })
  }

  static network(cause: unknown): ApiError {
    return new ApiError('network', 'Сетевой сбой: сервер недоступен', { networkCause: cause })
  }
}

export function toApiError(error: unknown): ApiError {
  return error instanceof ApiError ? error : ApiError.network(error)
}

type GetOkBody<P extends keyof paths> = paths[P] extends {
  get: { responses: infer Responses }
}
  ? Responses extends { 200: { content: { 'application/json': infer Body } } }
    ? Body
    : never
  : never

type PostOperation<P extends keyof paths> = NonNullable<paths[P]['post']>

type PostPaths = {
  [P in keyof paths]: PostOperation<P> extends never ? never : P
}[keyof paths]

type PostOkBody<P extends keyof paths> = PostOperation<P> extends { responses: infer Responses }
  ? Responses extends { 200: { content: { 'application/json': infer Body } } }
    ? Body
    : Responses extends { 204: unknown }
      ? undefined
      : never
  : never

/** Тело JSON-запроса операции post контракта; undefined, если тела нет. */
export type PostRequestBody<P extends keyof paths> = PostOperation<P> extends {
  requestBody: { content: { 'application/json': infer Body } }
}
  ? Body
  : undefined

export interface ApiGetOptions {
  pathParams?: Record<string, string>
  query?: QueryParams
}

export interface ApiPostOptions extends ApiGetOptions {
  /** Дополнительные заголовки запроса, например Idempotency-Key изменяющего действия. */
  headers?: Record<string, string>
}

function buildUrl(path: string, options?: ApiGetOptions): string {
  if (path !== API_ROOT && !path.startsWith(`${API_ROOT}/`)) {
    throw new Error(`Клиент обслуживает только пути ${API_ROOT}/: ${path}`)
  }
  let resolved = path
  for (const [key, value] of Object.entries(options?.pathParams ?? {})) {
    resolved = resolved.replace(new RegExp(`\\{${key}\\}`, 'g'), encodeURIComponent(value))
  }
  if (resolved.includes('{')) {
    throw new Error(`Не заданы параметры пути для ${path}`)
  }
  const entries = Object.entries(options?.query ?? {}).filter(
    (entry): entry is [string, string | number | boolean] => entry[1] !== undefined && entry[1] !== null,
  )
  if (entries.length > 0) {
    const search = new URLSearchParams()
    for (const [key, value] of entries) {
      search.set(key, String(value))
    }
    resolved = `${resolved}?${search.toString()}`
  }
  return resolved
}

/**
 * Типизированный GET по сгенерированным paths: путь проверяется на вхождение
 * в контракт, параметры пути подставляются в шаблон, query сериализуется.
 */
export async function apiGet<P extends keyof paths>(path: P, options?: ApiGetOptions): Promise<GetOkBody<P>> {
  const url = buildUrl(path, options)
  let response: Response
  try {
    response = await fetch(url, {
      method: 'GET',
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
  if (response.status === 204) {
    return undefined as GetOkBody<P>
  }
  return (await response.json()) as GetOkBody<P>
}

/**
 * Типизированный POST с JSON-телом по сгенерированным paths: путь проверяется
 * на вхождение в контракт, тело сериализуется в JSON, credentials same-origin,
 * чтобы серверная сессия в cookie применялась. Ответ 204 не имеет тела.
 * Серверные сбои несут ErrorResponse и превращаются в ApiError.
 */
export async function apiPostJson<P extends PostPaths>(
  path: P,
  body: PostRequestBody<P>,
  options?: ApiPostOptions,
): Promise<PostOkBody<P>> {
  const url = buildUrl(path, options)
  let response: Response
  try {
    response = await fetch(url, {
      method: 'POST',
      headers: { Accept: 'application/json', 'Content-Type': 'application/json', ...options?.headers },
      credentials: 'same-origin',
      body: body === undefined ? undefined : JSON.stringify(body),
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
  if (response.status === 204) {
    return undefined as PostOkBody<P>
  }
  return (await response.json()) as PostOkBody<P>
}
