import './states.css'

export function LoadingState({ label = 'Загрузка…' }: { label?: string }) {
  return (
    <div className="state state--loading" role="status">
      {label}
    </div>
  )
}
