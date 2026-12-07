import { render, screen } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { PlaceholderPage } from '../pages/PlaceholderPage'

describe('PlaceholderPage', () => {
  it('явно обозначает, что это заглушка, а не рабочий продукт', () => {
    render(<PlaceholderPage />)

    expect(screen.getByRole('main')).toHaveTextContent('Placeholder')
    expect(screen.getByText(/не рабочий продукт/i)).toBeInTheDocument()
  })
})
