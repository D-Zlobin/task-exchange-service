import { InboundErrorList } from '../features/inbound-errors/InboundErrorList'

/**
 * Общий реестр входящих ошибок (GET /api/operator/inbound-errors) с фильтрами
 * по состоянию, классу ошибки, идентификатору задания и поисковой строке.
 * Маршрут /inbound-errors подключается в App.tsx координатором и доступен
 * ролям OPERATOR и MANAGER (руководитель — только чтение на уровне сервера).
 */
export function InboundErrorsPage() {
  return (
    <main>
      <InboundErrorList />
    </main>
  )
}
