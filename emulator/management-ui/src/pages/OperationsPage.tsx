import { RoutePlaceholder } from '../components/RoutePlaceholder'

export default function OperationsPage() {
  return (
    <RoutePlaceholder
      title="Журнал входящих операций"
      endpoint="GET /management/api/operations"
      planned="Позже здесь появятся отдельные записи с operationId на каждую доставку, включая повторы одного businessTaskId. Журнал доступен только для чтения."
    />
  )
}
