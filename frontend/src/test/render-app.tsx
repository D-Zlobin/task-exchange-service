import { render } from '@testing-library/react'
import { MemoryRouter } from 'react-router-dom'
import { AppShell } from '../App'
import { AuthProvider } from '../features/auth/AuthProvider'

/** Приложение целиком (layout + маршруты) с собственным MemoryRouter. */
export function renderAppAt(path: string) {
  return render(
    <MemoryRouter initialEntries={[path]}>
      <AuthProvider>
        <AppShell />
      </AuthProvider>
    </MemoryRouter>,
  )
}
