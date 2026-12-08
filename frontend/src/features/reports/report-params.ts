/**
 * Параметры отчёта, живущие в query-строке адреса. Область (scope) в адрес не
 * пишется: она однозначно следует из роли пользователя, а не из ссылки.
 */
export interface ExecutionReportUrlParams {
  /** Логин инициатора; используется только общим отчётом. */
  initiator: string
  /** Нижняя граница периода, UTC ISO; пустая строка — без фильтра. */
  from: string
  /** Верхняя граница периода, UTC ISO; пустая строка — без фильтра. */
  to: string
  /** Номер страницы, zero-based. */
  page: number
}

function isUtcDateTime(value: string): boolean {
  return value !== '' && !Number.isNaN(new Date(value).getTime())
}

/**
 * Восстанавливает фильтры отчёта из query-строки адреса. Недопустимые
 * значения опускаются к значениям по умолчанию, чтобы сломанный адрес не
 * превращался в ошибку сервера.
 */
export function parseExecutionReportParams(searchParams: URLSearchParams): ExecutionReportUrlParams {
  const initiator = searchParams.get('initiator')?.trim() ?? ''
  const from = searchParams.get('from')?.trim() ?? ''
  const to = searchParams.get('to')?.trim() ?? ''
  const rawPage = Number(searchParams.get('page') ?? '0')
  return {
    initiator,
    from: isUtcDateTime(from) ? from : '',
    to: isUtcDateTime(to) ? to : '',
    page: Number.isInteger(rawPage) && rawPage >= 0 ? rawPage : 0,
  }
}

/** Собирает query-строку отчёта; значения по умолчанию в адрес не пишутся. */
export function buildExecutionReportSearch(params: ExecutionReportUrlParams): URLSearchParams {
  const next = new URLSearchParams()
  if (params.initiator) {
    next.set('initiator', params.initiator)
  }
  if (params.from) {
    next.set('from', params.from)
  }
  if (params.to) {
    next.set('to', params.to)
  }
  if (params.page > 0) {
    next.set('page', String(params.page))
  }
  return next
}

/**
 * Переводит локальное значение поля `datetime-local` в UTC ISO контракта.
 * Пустое и нераспознанное значения дают пустую строку — фильтр просто
 * не отправляется, а сломанный ввод не превращается в ошибку сервера.
 */
export function localInputValueToUtcIso(value: string): string {
  if (!value) {
    return ''
  }
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? '' : date.toISOString()
}

/** Показывает UTC ISO контракта в значении поля `datetime-local` локального пояса. */
export function utcIsoToLocalInputValue(iso: string): string {
  const date = new Date(iso)
  if (!iso || Number.isNaN(date.getTime())) {
    return ''
  }
  const pad = (part: number) => String(part).padStart(2, '0')
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`
}