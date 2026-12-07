import { useParams } from 'react-router-dom'
import { RoutePlaceholder } from '../components/RoutePlaceholder'

export default function TaskDetailPage() {
  const { businessTaskId } = useParams<{ businessTaskId: string }>()

  return (
    <RoutePlaceholder
      title="Карточка внешнего задания"
      endpoint="GET /management/api/tasks/{businessTaskId}"
      planned="Позже здесь появятся состояние приёма, число операций и факт бизнес-исполнения (не более одного на businessTaskId) без внутреннего статуса очереди основного приложения."
    >
      {businessTaskId ? (
        <p className="page-note">
          Идентификатор из адреса: <code>{businessTaskId}</code>
        </p>
      ) : null}
    </RoutePlaceholder>
  )
}
