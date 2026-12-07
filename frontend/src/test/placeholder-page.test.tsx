import { render, screen } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { PlaceholderPage } from '../pages/PlaceholderPage'

describe('PlaceholderPage', () => {
  it('явно сообщает, что функциональность появится позже, без имитации авторизации и данных', () => {
    render(<PlaceholderPage title="Вход" description="Форма входа появится позже." />)

    expect(screen.getByRole('heading', { name: 'Вход' })).toBeInTheDocument()
    expect(screen.getByText('Форма входа появится позже.')).toBeInTheDocument()
    expect(screen.getByText(/Placeholder/)).toBeInTheDocument()
    expect(screen.getByText(/появится на следующих этапах разработки/i)).toBeInTheDocument()
    expect(screen.getByText(/не имитируются/i)).toBeInTheDocument()
  })
})
