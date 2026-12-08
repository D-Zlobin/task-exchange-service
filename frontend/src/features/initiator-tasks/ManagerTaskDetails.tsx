import { TaskDetailsView } from './InitiatorTaskDetails'

/**
 * Карточка любого задания для руководителя: те же согласованные блоки и
 * полная значимая история, но без создания исправленной копии и любых других
 * изменяющих действий — только чтение.
 */
export function ManagerTaskDetails({ businessTaskId }: { businessTaskId: string }) {
  return <TaskDetailsView businessTaskId={businessTaskId} viewerRole="MANAGER" />
}
