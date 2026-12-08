import { fireEvent, screen } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import {
  DEMO_CREDENTIALS,
  DEMO_USERS,
  loginAlwaysFails,
  loginNetworkFails,
  loginSucceedsFor,
  meAnonymous,
  meAuthenticated,
  stubFetchRoutes,
} from './auth-helpers'
import { renderAppAt } from './render-app'

afterEach(() => {
  vi.unstubAllGlobals()
})

async function fillLoginForm(login: string, password: string) {
  fireEvent.change(screen.getByLabelText('Логин'), { target: { value: login } })
  fireEvent.change(screen.getByLabelText('Пароль'), { target: { value: password } })
  fireEvent.click(screen.getByRole('button', { name: 'Войти' }))
}

describe('страница входа', () => {
  it('анонимному посетителю показывает форму входа без навигации', async () => {
    stubFetchRoutes(meAnonymous())
    renderAppAt('/login')

    expect(await screen.findByRole('heading', { name: 'Вход в систему' })).toBeInTheDocument()
    expect(screen.queryByRole('navigation')).not.toBeInTheDocument()
  })

  it('начальная проверка сессии показывает индикатор загрузки', () => {
    const pending = new Promise<Response>(() => undefined)
    vi.stubGlobal('fetch', vi.fn(() => pending))
    renderAppAt('/login')

    expect(screen.getByRole('status')).toHaveTextContent('Проверка сессии…')
  })

  it.each(Object.keys(DEMO_USERS) as Array<keyof typeof DEMO_USERS>)(
    'вход роли %s отправляет учётные данные и показывает её меню',
    async (role) => {
      const fetchMock = stubFetchRoutes(
        meAnonymous(),
        loginSucceedsFor({
          [DEMO_USERS[role].login]: DEMO_USERS[role],
        }),
      )
      renderAppAt('/login')
      await screen.findByRole('heading', { name: 'Вход в систему' })

      await fillLoginForm(DEMO_CREDENTIALS[role].login, DEMO_CREDENTIALS[role].password)

      expect(fetchMock).toHaveBeenCalledWith(
        '/api/auth/login',
        expect.objectContaining({
          method: 'POST',
          credentials: 'same-origin',
          headers: expect.objectContaining({ 'Content-Type': 'application/json' }),
          body: JSON.stringify(DEMO_CREDENTIALS[role]),
        }),
      )
      expect(await screen.findByRole('heading', { name: 'Реестр заданий' })).toBeInTheDocument()
      expect(screen.getByText(DEMO_USERS[role].displayName!)).toBeInTheDocument()
    },
  )

  it('меню инициатора: своё создание есть, операторские разделов нет', async () => {
    stubFetchRoutes(meAnonymous(), loginSucceedsFor({ initiator: DEMO_USERS.INITIATOR }))
    renderAppAt('/login')
    await screen.findByRole('heading', { name: 'Вход в систему' })
    await fillLoginForm('initiator', 'initiator-password')

    expect(await screen.findByRole('heading', { name: 'Реестр заданий' })).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Создать задание' })).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Отчёты' })).toBeInTheDocument()
    expect(screen.queryByRole('link', { name: 'Входящие ошибки' })).not.toBeInTheDocument()
    expect(screen.queryByRole('link', { name: 'Внешний сервис' })).not.toBeInTheDocument()
    expect(screen.getByText('Иван Инициатор')).toBeInTheDocument()
    expect(screen.getByText('Инициатор')).toBeInTheDocument()
  })

  it('меню оператора: создания нет, операторские разделы есть', async () => {
    stubFetchRoutes(meAnonymous(), loginSucceedsFor({ operator: DEMO_USERS.OPERATOR }))
    renderAppAt('/login')
    await screen.findByRole('heading', { name: 'Вход в систему' })
    await fillLoginForm('operator', 'operator-password')

    expect(await screen.findByRole('heading', { name: 'Реестр заданий' })).toBeInTheDocument()
    expect(screen.queryByRole('link', { name: 'Создать задание' })).not.toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Входящие ошибки' })).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Внешний сервис' })).toBeInTheDocument()
    expect(screen.getByText('Оператор интеграции')).toBeInTheDocument()
  })

  it('меню руководителя: только чтение, создания нет', async () => {
    stubFetchRoutes(meAnonymous(), loginSucceedsFor({ manager: DEMO_USERS.MANAGER }))
    renderAppAt('/login')
    await screen.findByRole('heading', { name: 'Вход в систему' })
    await fillLoginForm('manager', 'manager-password')

    expect(await screen.findByRole('heading', { name: 'Реестр заданий' })).toBeInTheDocument()
    expect(screen.queryByRole('link', { name: 'Создать задание' })).not.toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Входящие ошибки' })).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Внешний сервис' })).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Отчёты' })).toBeInTheDocument()
    expect(screen.getByText('Руководитель')).toBeInTheDocument()
  })

  it('неверные данные: показывает ошибку сервера и очищает поле пароля', async () => {
    stubFetchRoutes(meAnonymous(), loginAlwaysFails())
    renderAppAt('/login')
    await screen.findByRole('heading', { name: 'Вход в систему' })

    await fillLoginForm('initiator', 'wrong-password')

    expect(await screen.findByRole('alert')).toHaveTextContent('Неверный логин или пароль')
    expect(screen.getByRole('heading', { name: 'Вход в систему' })).toBeInTheDocument()
    expect(screen.getByLabelText('Пароль')).toHaveValue('')
    expect(screen.getByRole('button', { name: 'Войти' })).toBeEnabled()
  })

  it('сетевой сбой входа: понятное сообщение без подмены данными', async () => {
    stubFetchRoutes(meAnonymous(), loginNetworkFails())
    renderAppAt('/login')
    await screen.findByRole('heading', { name: 'Вход в систему' })

    await fillLoginForm('initiator', 'initiator-password')

    expect(await screen.findByRole('alert')).toHaveTextContent('Сервер недоступен')
  })

  it('уже вошедшего перенаправляет со страницы входа в реестр', async () => {
    const fetchMock = stubFetchRoutes(meAuthenticated(DEMO_USERS.INITIATOR))
    renderAppAt('/login')

    expect(await screen.findByRole('heading', { name: 'Реестр заданий' })).toBeInTheDocument()
    expect(screen.queryByRole('heading', { name: 'Вход в систему' })).not.toBeInTheDocument()
    expect(fetchMock).not.toHaveBeenCalledWith('/api/auth/login', expect.anything())
  })
})
