import { useParams } from 'react-router-dom'
import { EmptyState } from '../components/EmptyState'
import { InboundErrorDetails } from '../features/inbound-errors/InboundErrorDetails'

/**
 * Карточка входящей ошибки (GET /api/operator/inbound-errors/{id}): очищенный
 * payload, диагностика, связанные идентификаторы, история обработки и действия
 * оператора reprocess/resolve (WP-04-06). Маршрут /inbound-errors/:id
 * подключается в App.tsx координатором; роль MANAGER получает представление
 * только для чтения.
 */
export function InboundErrorDetailsPage() {
  const { id } = useParams<{ id: string }>()

  if (!id) {
    return (
      <main>
        <EmptyState
          title="Карточка входящей ошибки"
          description="В адресе отсутствует идентификатор ошибки. Откройте запись из реестра."
        />
      </main>
    )
  }

  return (
    <main>
      <InboundErrorDetails errorId={id} />
    </main>
  )
}
