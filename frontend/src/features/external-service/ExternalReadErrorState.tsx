import { formatUtcAsLocal } from '../../api/datetime'
import type { ApiError } from '../../api/client'
import { ErrorState } from '../../components/ErrorState'
import { isExternalReadError } from './api'
import './external-service.css'

/**
 * Ошибка чтения внешнего сервиса. Контрактная 502 `EXTERNAL_READ_ERROR`
 * показывается явно: сообщение сервера и время последней успешной попытки
 * чтения эмулятора; до первого успешного чтения (`lastSuccessfulReadAt` равен
 * null) это состояние называется прямо. Устаревшие данные и пустой журнал
 * вместо ошибки не показываются. Прочие сбои (сеть, 4xx/5xx основного
 * backend) отображаются общим блоком ошибки. Общий компонент всех внешних
 * журналов; руководитель (WP-04-12) использует те же представления.
 */
export function ExternalReadErrorState({
  error,
  onRetry,
}: {
  error: ApiError
  onRetry: () => void
}) {
  if (!isExternalReadError(error)) {
    return <ErrorState error={error} onRetry={onRetry} retryLabel="Повторить загрузку" />
  }
  return (
    <div className="state state--error" role="alert">
      <p className="state__title">Внешний сервис недоступен</p>
      <p className="state__description">{error.message}</p>
      <p className="state__code">
        {error.lastSuccessfulReadAt
          ? `Последнее успешное чтение: ${formatUtcAsLocal(error.lastSuccessfulReadAt)}`
          : 'Успешных чтений внешнего сервиса ещё не было.'}
      </p>
      <p className="external-read-error__note">
        Данные эмулятора не показаны, чтобы устаревший журнал не выглядел актуальным.
      </p>
      <button type="button" className="state__retry" onClick={onRetry}>
        Повторить загрузку
      </button>
    </div>
  )
}
