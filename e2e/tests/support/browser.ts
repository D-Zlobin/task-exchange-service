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

/** Новая страница с отслеживанием ошибок и загруженного JS. */
export async function newTrackedPage(browser: Browser): Promise<TrackedPage> {
  const page = await browser.newPage()
  const errors: string[] = []
  const jsBundles = new Set<string>()
  page.on('pageerror', (error) => errors.push(`pageerror: ${error.message}`))
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push(`console.error: ${message.text()}`)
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
