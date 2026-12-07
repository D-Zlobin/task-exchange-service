import { RoutePlaceholder } from '../components/RoutePlaceholder'

export default function AuditPage() {
  return (
    <RoutePlaceholder
      title="Внешний аудит действий"
      endpoint="GET /management/api/audit"
      planned="Позже здесь появятся записи с автором, временем, пресетом и ссылками на созданные или доставленные результаты. Журнал доступен только для чтения; основной backend авторство подменить не может."
    />
  )
}
