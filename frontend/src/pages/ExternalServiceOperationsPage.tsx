import { ExternalOperationsJournal } from '../features/external-service/ExternalOperationsJournal'

/**
 * Внешний журнал входящих операций (/external-service/operations, GET
 * /api/external-service/operations): отдельная запись с operation_id на
 * каждую доставку. Только чтение; маршрут доступен ролям OPERATOR и MANAGER.
 */
export function ExternalServiceOperationsPage() {
  return (
    <main>
      <ExternalOperationsJournal />
    </main>
  )
}
