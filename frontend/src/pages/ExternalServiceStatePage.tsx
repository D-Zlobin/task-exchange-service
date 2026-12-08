import { ExternalServiceStateView } from '../features/external-service/ExternalServiceState'

/**
 * Состояние внешнего сервиса (/external-service): активный пресет и
 * независимые счётчики эмулятора через read-only прокси основного backend
 * (GET /api/external-service/state). Управляющих действий нет; при
 * недоступном эмуляторе показывается явная ошибка чтения со временем
 * последней успешной попытки. Маршрут доступен ролям OPERATOR и MANAGER.
 */
export function ExternalServiceStatePage() {
  return (
    <main>
      <section className="task-list" aria-label="Внешний сервис">
        <div className="task-list__header">
          <h1>Внешний сервис</h1>
        </div>
        <p className="task-list__meta">
          Состояние и журналы эмулятора доступны только для чтения через основной backend.
          Управление пресетами и доставкой выполняет владелец в независимой консоли эмулятора.
        </p>
        <ExternalServiceStateView />
      </section>
    </main>
  )
}
