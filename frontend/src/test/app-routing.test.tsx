import { render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router-dom'
import { describe, expect, it } from 'vitest'
import { AppRoutes } from '../App'

function renderAt(path: string) {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <AppRoutes />
    </MemoryRouter>,
  )
}

describe('AppRoutes: маршруты-заглушки', () => {
  it.each([
    ['/login', 'Вход'],
    ['/tasks', 'Реестр заданий'],
    ['/inbound-errors', 'Входящие ошибки'],
    ['/external-service', 'Внешний сервис: состояние'],
    ['/external-service/tasks', 'Внешние задания'],
    ['/external-service/operations', 'Внешние операции'],
    ['/external-service/executions', 'Внешние исполнения'],
    ['/external-service/results', 'Внешние результаты'],
    ['/external-service/audit', 'Внешний аудит'],
    ['/reports/executions', 'Отчёт фактического успеха'],
  ])('путь %s показывает заглушку «%s» с пометкой о будущей функциональности', (path, heading) => {
    renderAt(path)

    expect(screen.getByRole('heading', { name: heading })).toBeInTheDocument()
    expect(screen.getByText(/появ[^ ]+ позже/i)).toBeInTheDocument()
  })

  it('карточка задания читает businessTaskId из адреса', () => {
    renderAt('/tasks/11111111-2222-3333-4444-555555555555')

    expect(screen.getByRole('heading', { name: 'Карточка задания' })).toBeInTheDocument()
    expect(screen.getByText(/11111111-2222-3333-4444-555555555555/)).toBeInTheDocument()
  })

  it('корень перенаправляет на реестр заданий', () => {
    renderAt('/')

    expect(screen.getByRole('heading', { name: 'Реестр заданий' })).toBeInTheDocument()
  })

  it('неизвестный адрес показывает заглушку «Страница не найдена»', () => {
    renderAt('/no-such-page')

    expect(screen.getByRole('heading', { name: 'Страница не найдена' })).toBeInTheDocument()
  })
})
