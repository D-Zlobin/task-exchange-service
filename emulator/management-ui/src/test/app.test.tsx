import { render, screen } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import App from '../App'

describe('placeholder-страница консоли владельца', () => {
  it('показывает явно обозначенный каркас без управляющих элементов', () => {
    render(<App />)

    expect(
      screen.getByRole('heading', { name: 'Консоль владельца эмулятора' }),
    ).toBeInTheDocument()
    expect(screen.getByText(/каркас/i)).toBeInTheDocument()

    expect(screen.queryByRole('button')).not.toBeInTheDocument()
    expect(screen.queryByRole('textbox')).not.toBeInTheDocument()
  })
})
