import { ExternalResultsJournal } from '../features/external-service/ExternalResultsJournal'

/**
 * Журнал результатов и попыток их доставки (/external-service/results, GET
 * /api/external-service/results): первичные и исправленные результаты, дубли
 * и задержки. Только чтение; маршрут доступен ролям OPERATOR и MANAGER.
 */
export function ExternalServiceResultsPage() {
  return (
    <main>
      <ExternalResultsJournal />
    </main>
  )
}
