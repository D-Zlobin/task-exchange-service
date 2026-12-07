import { fireEvent, render, screen } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { ApiError } from '../api/client'
import { EmptyState } from '../components/EmptyState'
import { ErrorState } from '../components/ErrorState'
import { LoadingState } from '../components/LoadingState'

describe('Состояния запросов', () => {
  it('LoadingState показывает статус загрузки', () => {
    render(<LoadingState />)

    expect(screen.getByRole('status')).toHaveTextContent('Загрузка')
  })

  it('EmptyState показывает сообщение о пустом результате', () => {
    render(<EmptyState title="Заданий нет" description="Созданные задания появятся здесь." />)

    expect(screen.getByText('Заданий нет')).toBeInTheDocument()
    expect(screen.getByText('Созданные задания появятся здесь.')).toBeInTheDocument()
  })

  it('ErrorState показывает серверную ошибку из контракта и кнопку повтора', () => {
    const onRetry = vi.fn()
    const error = ApiError.http(403, {
      timestamp: '2026-12-07T10:00:00Z',
      status: 403,
      code: 'FORBIDDEN',
      message: 'Действие запрещено для роли',
      path: '/api/tasks',
    })

    render(<ErrorState error={error} onRetry={onRetry} />)

    expect(screen.getByRole('alert')).toHaveTextContent('Не удалось загрузить данные')
    expect(screen.getByText('Действие запрещено для роли')).toBeInTheDocument()
    expect(screen.getByText('Код ошибки: FORBIDDEN')).toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: 'Повторить' }))
    expect(onRetry).toHaveBeenCalledTimes(1)
  })

  it('ErrorState различает сетевой сбой и не показывает его как пустой список', () => {
    const error = ApiError.network(new TypeError('fetch failed'))

    render(<ErrorState error={error} />)

    expect(screen.getByRole('alert')).toHaveTextContent('Сбой связи с сервером')
    expect(screen.getByText(/Проверьте соединение/)).toBeInTheDocument()
    expect(screen.queryByText('Пока нет данных')).not.toBeInTheDocument()
  })
})
