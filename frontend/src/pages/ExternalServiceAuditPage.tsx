import { ExternalAuditJournal } from '../features/external-service/ExternalAuditJournal'

/**
 * Внешний аудит действий владельца (/external-service/audit, GET
 * /api/external-service/audit): смены пресетов, создание и доставка
 * результатов с автором и временем. Только чтение; маршрут доступен ролям
 * OPERATOR и MANAGER.
 */
export function ExternalServiceAuditPage() {
  return (
    <main>
      <ExternalAuditJournal />
    </main>
  )
}
