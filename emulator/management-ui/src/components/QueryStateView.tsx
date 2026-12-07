import { ManagementApiError, ManagementNetworkError } from '../api/client'

export function LoadingBlock({ label = 'Загрузка…' }: { label?: string }) {
  return (
    <p className="state-block" role="status">
      {label}
    </p>
  )
}

export function EmptyBlock({ label }: { label: string }) {
  return <p className="state-block state-block--empty">{label}</p>
}

export function describeError(error: unknown): string {
  if (error instanceof ManagementApiError) {
    const fields =
      error.fieldErrors.length > 0
        ? ` Поля: ${error.fieldErrors.map((f) => `${f.field} (${f.message})`).join(', ')}.`
        : ''
    return `Ошибка управляющего API (${error.code}, HTTP ${error.status}): ${error.message}.${fields}`
  }
  if (error instanceof ManagementNetworkError) {
    return 'Сетевой сбой: эмулятор не ответил. Данные не загружены и не подменены пустым журналом; проверьте доступность эмулятора и повторите попытку.'
  }
  return 'Неизвестная ошибка загрузки данных.'
}

export function ErrorBlock({
  error,
  onRetry,
  retryLabel = 'Повторить',
}: {
  error: unknown
  onRetry: () => void
  retryLabel?: string
}) {
  return (
    <div className="state-block state-block--error" role="alert">
      <p>{describeError(error)}</p>
      <button type="button" onClick={onRetry}>
        {retryLabel}
      </button>
    </div>
  )
}
