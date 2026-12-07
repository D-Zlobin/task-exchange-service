import { RoutePlaceholder } from '../components/RoutePlaceholder'

export default function ResultsPage() {
  return (
    <RoutePlaceholder
      title="Журнал результатов и доставок"
      endpoint="GET /management/api/results"
      planned="Позже здесь появятся первичные и исправленные результаты, дубли, задержки и попытки доставки с монотонным sequence. Управляющие действия — создание исправленного результата (POST /management/api/tasks/{businessTaskId}/results) и ручная доставка (POST /management/api/results/release) — добавляются следующими шагами."
    />
  )
}
