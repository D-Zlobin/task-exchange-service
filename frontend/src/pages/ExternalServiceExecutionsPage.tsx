import { ExternalExecutionsJournal } from '../features/external-service/ExternalExecutionsJournal'

/**
 * Независимый журнал бизнес-исполнений (/external-service/executions, GET
 * /api/external-service/executions): фактические исполнения эмулятора,
 * независимые от основной БД. Только чтение; маршрут доступен ролям
 * OPERATOR и MANAGER.
 */
export function ExternalServiceExecutionsPage() {
  return (
    <main>
      <ExternalExecutionsJournal />
    </main>
  )
}
