import { RoutePlaceholder } from '../components/RoutePlaceholder'

export default function SummaryPage() {
  return (
    <RoutePlaceholder
      title="Сводная панель эмулятора"
      endpoint="GET /management/api/state"
      planned="Позже здесь появятся активный пресет и независимые счётчики эмулятора (принято заданий, получено операций, исполнено, ожидает доставки результатов); заранее заданные значения показываться не будут."
    />
  )
}
