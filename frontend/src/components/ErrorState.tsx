import type { ApiError } from '../api/client'
import './states.css'

/**
 * Ошибка чтения с возможностью повтора. Сетевой сбой и серверная ошибка
 * показываются раздельно; пустой список вместо ошибки не подставляется.
 */
export function ErrorState({
  error,
  onRetry,
  retryLabel = 'Повторить',
}: {
  error: ApiError
  onRetry?: () => void
  retryLabel?: string
}) {
  const isNetwork = error.kind === 'network'
  return (
    <div className="state state--error" role="alert">
      <p className="state__title">{isNetwork ? 'Сбой связи с сервером' : 'Не удалось загрузить данные'}</p>
      <p className="state__description">
        {isNetwork ? 'Проверьте соединение и повторите попытку.' : error.message}
      </p>
      {error.code ? <p className="state__code">Код ошибки: {error.code}</p> : null}
      {onRetry ? (
        <button type="button" className="state__retry" onClick={onRetry}>
          {retryLabel}
        </button>
      ) : null}
    </div>
  )
}
