import type { ReactNode } from 'react'

/**
 * Явная пометка маршрута-заглушки шага 1: экран ничего не запрашивает и не
 * показывает данные, а только называет связанный endpoint контракта, который
 * станет основой функционального экрана следующих пакетов.
 */
export function RoutePlaceholder({
  title,
  endpoint,
  planned,
  children,
}: {
  title: string
  endpoint: string
  planned: string
  children?: ReactNode
}) {
  return (
    <section>
      <h1>{title}</h1>
      <p className="page-note">
        Маршрут-заглушка шага 1: экран сейчас ничего не запрашивает и не отображает данные.
        Связанный endpoint контракта — <code>{endpoint}</code>. {planned}
      </p>
      {children}
    </section>
  )
}
