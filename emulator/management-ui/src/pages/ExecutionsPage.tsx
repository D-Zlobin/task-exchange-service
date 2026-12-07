import { RoutePlaceholder } from '../components/RoutePlaceholder'

export default function ExecutionsPage() {
  return (
    <RoutePlaceholder
      title="Журнал бизнес-исполнений"
      endpoint="GET /management/api/executions"
      planned="Позже здесь появится независимый журнал фактических исполнений: на один businessTaskId — не более одной записи; редактирование из UI и API недоступно."
    />
  )
}
