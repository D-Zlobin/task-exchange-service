import { RoutePlaceholder } from '../components/RoutePlaceholder'

export default function TasksPage() {
  return (
    <RoutePlaceholder
      title="Внешние задания"
      endpoint="GET /management/api/tasks"
      planned="Позже здесь появятся реестр заданий с поиском по businessTaskId, фильтром по внешнему состоянию и пагинацией."
    />
  )
}
