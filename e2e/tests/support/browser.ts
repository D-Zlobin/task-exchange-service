import { expect, type Browser, type Page } from '@playwright/test'

export const MAIN_UI_URL = process.env.E2E_MAIN_UI_URL ?? 'http://127.0.0.1'
export const CONSOLE_URL = process.env.E2E_CONSOLE_URL ?? 'http://127.0.0.1:8081'
export const BACKEND_URL = process.env.E2E_BACKEND_URL ?? 'http://127.0.0.1:8080'
export const EMULATOR_URL = process.env.E2E_EMULATOR_URL ?? 'http://127.0.0.1:8081'

export interface TrackedPage {
  page: Page
  /** Ошибки страницы (неперехваченные исключения) и console.error браузера. */
  errors: string[]
  /** Пути успешно загруженных JS-бандлов своего origin. */
  jsBundles: Set<string>
  assertClean: (context: string) => void
}

/** Предикат для осознанно проигнорированных console.error (например, намеренный abort ответа). */
export interface TrackedPageOptions {
  ignoreConsoleError?: (message: string) => boolean
}

/** Штатный ответ API с ожидаемым сценарием HTTP-статусом, а не ошибка выполнения страницы. */
export function isConsoleHttpStatus(...statuses: number[]): (message: string) => boolean {
  const expected = new RegExp(
    `^Failed to load resource: the server responded with a status of (?:${statuses.join('|')}) \\(\\)$`,
  )
  return (message) => expected.test(message)
}

/** Новая страница с отслеживанием ошибок и загруженного JS. */
export async function newTrackedPage(
  browser: Browser,
  options?: TrackedPageOptions,
): Promise<TrackedPage> {
  const context = await browser.newContext()
  const page = await context.newPage()
  const errors: string[] = []
  const jsBundles = new Set<string>()
  page.on('pageerror', (error) => errors.push(`pageerror: ${error.message}`))
  page.on('console', (message) => {
    if (message.type() === 'error' && !options?.ignoreConsoleError?.(message.text())) {
      errors.push(`console.error: ${message.text()}`)
    }
  })
  page.on('response', (response) => {
    const url = new URL(response.url())
    if (url.origin === MAIN_UI_URL || url.origin === CONSOLE_URL) {
      if (url.pathname.endsWith('.js') && response.ok()) jsBundles.add(url.pathname)
    }
  })
  return {
    page,
    errors,
    jsBundles,
    assertClean: (context: string) => {
      expect.soft(errors, `Ошибки страницы (${context})`).toEqual([])
      expect.soft(
        jsBundles.size,
        `JS-бандл не загрузился ни на одной странице (${context})`,
      ).toBeGreaterThan(0)
    },
  }
}

/** Открывает маршрут и ждёт отрисовки заголовка первого уровня. */
export async function openRoute(
  tracked: TrackedPage,
  baseUrl: string,
  route: string,
  heading?: string | RegExp,
): Promise<void> {
  const response = await tracked.page.goto(new URL(route, baseUrl).toString(), {
    waitUntil: 'load',
  })
  expect(response?.ok(), `Маршрут ${route} вернул HTTP ${response?.status()}`).toBeTruthy()
  const h1 = tracked.page.getByRole('heading', { level: 1 }).first()
  await expect(h1, `Заголовок маршрута ${route}`).toBeVisible()
  if (heading !== undefined) {
    await expect(h1).toHaveText(heading)
  }
}

/** Клиентский переход по ссылке SPA. */
export async function followNavLink(tracked: TrackedPage, label: string): Promise<void> {
  await tracked.page.getByRole('link', { name: label }).click()
  await expect(tracked.page.getByRole('heading', { level: 1 }).first()).toBeVisible()
}

/** GET actuator-ендпоинта; возвращает статус и тело. */
export async function httpGet(
  url: string,
): Promise<{ status: number; body: string }> {
  const response = await fetch(url, { signal: AbortSignal.timeout(10_000) })
  return { status: response.status, body: await response.text() }
}

/** Демонстрационные пользователи внутренних ролей (seed V4 основной БД). */
export interface InternalUser {
  login: string
  password: string
  displayName: string
  roleLabel: string
}

export const INTERNAL_USERS = {
  initiator: {
    login: 'initiator',
    password: 'initiator-password',
    displayName: 'Демо-инициатор',
    roleLabel: 'Инициатор',
  },
  operator: {
    login: 'operator',
    password: 'operator-password',
    displayName: 'Демо-оператор',
    roleLabel: 'Оператор интеграции',
  },
  manager: {
    login: 'manager',
    password: 'manager-password',
    displayName: 'Демо-руководитель',
    roleLabel: 'Руководитель',
  },
} as const satisfies Record<string, InternalUser>

/** Демонстрационный владелец независимой консоли (seed V3 БД эмулятора). */
export const OWNER_USER = { login: 'owner', password: 'owner-password' } as const

/** Открывает страницу входа основного SPA и ждёт её заголовок. */
export async function openInternalLogin(tracked: TrackedPage): Promise<void> {
  await tracked.page.goto(new URL('/login', MAIN_UI_URL).toString())
  await expect(
    tracked.page.getByRole('heading', { level: 1, name: 'Вход в систему' }),
  ).toBeVisible()
}

/** Входит в основной SPA по логину/паролю; проверяет имя и роль в шапке. */
export async function loginInternal(tracked: TrackedPage, user: InternalUser): Promise<void> {
  await openInternalLogin(tracked)
  await tracked.page.getByLabel('Логин', { exact: true }).fill(user.login)
  await tracked.page.getByLabel('Пароль', { exact: true }).fill(user.password)
  await tracked.page.getByRole('button', { name: 'Войти', exact: true }).click()
  await expect(
    tracked.page.getByRole('heading', { level: 1, name: 'Реестр заданий' }),
  ).toBeVisible()
  await expect(tracked.page.locator('.app-header__user-name')).toHaveText(user.displayName)
  await expect(tracked.page.locator('.app-header__user-role')).toHaveText(user.roleLabel)
}

/** Завершает серверную сессию основного SPA; ожидает возврата на страницу входа. */
export async function logoutInternal(tracked: TrackedPage): Promise<void> {
  await tracked.page.getByRole('button', { name: 'Выйти', exact: true }).click()
  await expect(
    tracked.page.getByRole('heading', { level: 1, name: 'Вход в систему' }),
  ).toBeVisible()
}

/** Открывает страницу входа консоли владельца и ждёт её заголовок. */
export async function openOwnerLogin(tracked: TrackedPage): Promise<void> {
  await tracked.page.goto(new URL('/login', CONSOLE_URL).toString())
  await expect(
    tracked.page.getByRole('heading', { level: 1, name: 'Вход владельца' }),
  ).toBeVisible()
}

/** Входит в независимую консоль владельца; проверяет сводку и блок пользователя. */
export async function loginOwner(tracked: TrackedPage): Promise<void> {
  await openOwnerLogin(tracked)
  await tracked.page.getByLabel('Логин владельца').fill(OWNER_USER.login)
  await tracked.page.getByLabel('Пароль', { exact: true }).fill(OWNER_USER.password)
  await tracked.page.getByRole('button', { name: 'Войти', exact: true }).click()
  await expect(
    tracked.page.getByRole('heading', { level: 1, name: 'Сводная панель эмулятора' }),
  ).toBeVisible()
  await expect(tracked.page.locator('.app-header__user')).toContainText(
    `Владелец: ${OWNER_USER.login}`,
  )
}

/** Завершает сессию владельца; ожидает страницу входа консоли. */
export async function logoutOwner(tracked: TrackedPage): Promise<void> {
  await tracked.page.getByRole('button', { name: 'Выйти', exact: true }).click()
  await expect(
    tracked.page.getByRole('heading', { level: 1, name: 'Вход владельца' }),
  ).toBeVisible()
}

/** Ключ localStorage черновика инициатора (контракт draft-storage основного SPA). */
export function draftStorageKey(login: string, draftId: string): string {
  return `secreate.initiator-draft.v1.${login}.${draftId}`
}

/** Читает JSON-запись localStorage страницы; null, если записи нет. */
export async function readLocalStorageJson(
  page: Page,
  key: string,
): Promise<Record<string, unknown> | null> {
  return page.evaluate((storageKey) => {
    const raw = localStorage.getItem(storageKey)
    return raw === null ? null : (JSON.parse(raw) as Record<string, unknown>)
  }, key)
}
