import { expect, type Browser, type Locator, type Page } from '@playwright/test'
import {
  EMULATOR_URL,
  MAIN_SESSION_COOKIE,
  expectApiError,
  sendJson,
  withExtraHeaders,
  type JsonResult,
} from '../../../support/api'
import {
  CONSOLE_URL,
  MAIN_UI_URL,
  newTrackedPage,
  type InternalUser,
  type TrackedPage,
  type TrackedPageOptions,
} from '../../../support/browser'

/**
 * Helpers пакета WP-05-03 (П17: полный UI-путь и доступность взаимодействий).
 * Только реальные взаимодействия: браузерные действия в обоих UI (основной SPA
 * и независимая консоль владельца) строго на назначенной координатором
 * минимальной ширине 1280×800 px и клавиатурное управление формами
 * (Tab/Shift+Tab/Enter/Space по семантике controls). Общие helpers
 * (api.ts, browser.ts, compose.ts, delivery.ts, full-journey/support/journey.ts)
 * переиспользуются без изменений; здесь — только специфика пакета: минимальный
 * viewport, клавиатурные сценарии входа/создания/выбора пресета, проверка
 * отсутствия горизонтальной прокрутки и запрета управляющего API эмулятора
 * для внутренней роли. Прямой SQL не используется вовсе.
 */

/** Назначенная координатором минимальная ширина обоих UI (П17.9). */
export const MIN_VIEWPORT = { width: 1280, height: 800 } as const

/**
 * Новая страница строго на минимальной ширине 1280×800 px с отслеживанием
 * ошибок страницы. Viewport задаётся явно и сверяется — скрытый выбор другой
 * ширины исключён.
 */
export async function newMinWidthPage(
  browser: Browser,
  options?: TrackedPageOptions,
): Promise<TrackedPage> {
  const tracked = await newTrackedPage(browser, options)
  await tracked.page.setViewportSize(MIN_VIEWPORT)
  expect(tracked.page.viewportSize(), 'viewport страницы — ровно 1280×800').toEqual(MIN_VIEWPORT)
  return tracked
}

/**
 * Проверяет, что страница не требует горизонтальной прокрутки на минимальной
 * ширине: ширина содержимого не превышает доступную ширину viewport.
 */
export async function expectNoHorizontalOverflow(page: Page, context: string): Promise<void> {
  const metrics = await page.locator('html').evaluate((el) => ({
    scrollWidth: el.scrollWidth,
    clientWidth: el.clientWidth,
  }))
  expect(
    metrics.scrollWidth,
    `${context}: содержимое помещается по ширине ${MIN_VIEWPORT.width} px без горизонтальной прокрутки`,
  ).toBeLessThanOrEqual(metrics.clientWidth + 1)
}

/**
 * Переводит фокус на целевой элемент нажатиями Tab (клавиатурная навигация по
 * семантике controls) и ждёт, пока элемент не получит фокус. Число нажатий
 * ограничено: если фокус не достиг цели за maxTabs, проверка падает с явной
 * диагностикой, а не продолжает вслепую.
 */
export async function tabUntilFocused(page: Page, target: Locator, maxTabs = 30): Promise<void> {
  await expect(target, 'целевой элемент клавиатурной навигации видим').toBeVisible()
  const isFocused = () =>
    target.evaluate((el) => el.ownerDocument.activeElement === el).catch(() => false)
  for (let attempt = 0; attempt <= maxTabs; attempt++) {
    if (await isFocused()) return
    await page.keyboard.press('Tab')
  }
  expect(await isFocused(), `фокус на целевом элементе после не более чем ${maxTabs} нажатий Tab`).toBe(true)
}

/**
 * Активирует сфокусированный control клавиатурой: Enter для отправки формы,
 * Space для обычной кнопки (обе — семантика активации button по спецификации).
 */
export async function activateByKeyboard(
  page: Page,
  target: Locator,
  key: 'Enter' | 'Space' = 'Enter',
  maxTabs = 30,
): Promise<void> {
  await tabUntilFocused(page, target, maxTabs)
  await page.keyboard.press(key)
}

/**
 * Вход в основной SPA строго с клавиатуры: Tab до поля логина, ввод, Tab к
 * паролю, Shift+Tab обратно к логину и снова Tab к паролю (обратная навигация),
 * Tab к кнопке «Войти», Enter. Пароль не отображается и не сохраняется.
 */
export async function loginInternalByKeyboard(tracked: TrackedPage, user: InternalUser): Promise<void> {
  await tracked.page.goto(new URL('/login', MAIN_UI_URL).toString())
  await expect(
    tracked.page.getByRole('heading', { level: 1, name: 'Вход в систему' }),
  ).toBeVisible()
  const loginInput = tracked.page.getByLabel('Логин', { exact: true })
  const passwordInput = tracked.page.getByLabel('Пароль', { exact: true })
  const submit = tracked.page.getByRole('button', { name: 'Войти', exact: true })

  await tabUntilFocused(tracked.page, loginInput)
  await tracked.page.keyboard.type(user.login)
  await tracked.page.keyboard.press('Tab')
  await expect(passwordInput, 'Tab переводит фокус с логина на пароль').toBeFocused()
  await tracked.page.keyboard.press('Shift+Tab')
  await expect(loginInput, 'Shift+Tab возвращает фокус на логин').toBeFocused()
  await tracked.page.keyboard.press('Tab')
  await expect(passwordInput, 'повторный Tab снова переводит фокус на пароль').toBeFocused()
  await tracked.page.keyboard.type(user.password)
  await tracked.page.keyboard.press('Tab')
  await expect(submit, 'Tab переводит фокус с пароля на кнопку «Войти»').toBeFocused()
  await tracked.page.keyboard.press('Enter')

  await expect(
    tracked.page.getByRole('heading', { level: 1, name: 'Реестр заданий' }),
  ).toBeVisible()
  await expect(tracked.page.locator('.app-header__user-name')).toHaveText(user.displayName)
  await expect(tracked.page.locator('.app-header__user-role')).toHaveText(user.roleLabel)
}

/**
 * Вход владельца в независимую консоль строго с клавиатуры: Tab до поля
 * логина владельца, ввод, Tab к паролю, Tab к кнопке «Войти», Enter.
 */
export async function loginOwnerByKeyboard(tracked: TrackedPage, login: string, password: string): Promise<void> {
  await tracked.page.goto(new URL('/login', CONSOLE_URL).toString())
  await expect(
    tracked.page.getByRole('heading', { level: 1, name: 'Вход владельца' }),
  ).toBeVisible()
  const loginInput = tracked.page.getByLabel('Логин владельца')
  const passwordInput = tracked.page.getByLabel('Пароль', { exact: true })
  const submit = tracked.page.getByRole('button', { name: 'Войти', exact: true })

  await tabUntilFocused(tracked.page, loginInput)
  await tracked.page.keyboard.type(login)
  await tracked.page.keyboard.press('Tab')
  await expect(passwordInput, 'Tab переводит фокус на пароль владельца').toBeFocused()
  await tracked.page.keyboard.type(password)
  await tracked.page.keyboard.press('Tab')
  await expect(submit, 'Tab переводит фокус на кнопку «Войти» консоли').toBeFocused()
  await tracked.page.keyboard.press('Enter')

  await expect(
    tracked.page.getByRole('heading', { level: 1, name: 'Сводная панель эмулятора' }),
  ).toBeVisible()
}

/**
 * Создание задания инициатором строго с клавиатуры: Tab до поля названия,
 * ввод, Tab к описанию, ввод, Tab к кнопке «Создать задание», Enter. Возвращает
 * businessTaskId созданного задания.
 */
export async function createTaskByKeyboard(
  tracked: TrackedPage,
  title: string,
  description: string,
): Promise<string> {
  await tracked.page.goto(new URL('/tasks/new', MAIN_UI_URL).toString())
  await expect(tracked.page).toHaveURL(/\/tasks\/new\?draftId=[0-9a-f-]{36}$/)
  const titleInput = tracked.page.getByLabel('Название')
  const descriptionInput = tracked.page.getByLabel('Описание')
  const submit = tracked.page.getByRole('button', { name: 'Создать задание', exact: true })

  await tabUntilFocused(tracked.page, titleInput)
  await tracked.page.keyboard.type(title)
  await tracked.page.keyboard.press('Tab')
  await expect(descriptionInput, 'Tab переводит фокус с названия на описание').toBeFocused()
  await tracked.page.keyboard.type(description)
  await tracked.page.keyboard.press('Tab')
  await expect(submit, 'Tab переводит фокус с описания на «Создать задание»').toBeFocused()
  await tracked.page.keyboard.press('Enter')

  await expect(
    tracked.page.getByRole('heading', { level: 2, name: 'Задание создано' }),
  ).toBeVisible({ timeout: 30_000 })
  const href = await tracked.page.getByRole('link', { name: 'Перейти к заданию' }).getAttribute('href')
  expect(href).toMatch(/^\/tasks\/[0-9a-f-]{36}$/)
  return href!.slice('/tasks/'.length)
}

/**
 * Выбор глобального пресета в консоли строго с клавиатуры: Tab до активной
 * радиокнопки группы пресетов, стрелками (семантика radio group) до целевого
 * пресета, Tab к «Изменить пресет», Enter, в диалоге Tab к «Подтвердить смену
 * пресета», Enter. No-op, если целевой пресет уже активен.
 */
export async function selectPresetByKeyboard(
  tracked: TrackedPage,
  preset: string,
): Promise<void> {
  await tracked.page.goto(CONSOLE_URL)
  await expect(
    tracked.page.getByRole('heading', { level: 1, name: 'Сводная панель эмулятора' }),
  ).toBeVisible()
  const targetRadio = tracked.page.getByRole('radio', { name: new RegExp(preset) })
  if (await targetRadio.isChecked()) return

  // Радиогруппа — один таб-стоп: фокус встаёт на активную радиокнопку, дальше
  // стрелки перемещают выбор по семантике radio group.
  const checkedRadio = tracked.page.locator('input[type="radio"][name="scenario-preset"]:checked')
  await tabUntilFocused(tracked.page, checkedRadio)
  for (let move = 0; move < 8 && !(await targetRadio.isChecked()); move++) {
    await tracked.page.keyboard.press('ArrowDown')
  }
  await expect(targetRadio, `пресет ${preset} выбран стрелками`).toBeChecked()

  const changeButton = tracked.page.getByRole('button', { name: 'Изменить пресет' })
  await tabUntilFocused(tracked.page, changeButton, 5)
  await tracked.page.keyboard.press('Enter')
  const confirmButton = tracked.page.getByRole('button', { name: 'Подтвердить смену пресета' })
  await expect(confirmButton).toBeVisible()
  await tabUntilFocused(tracked.page, confirmButton, 5)
  await tracked.page.keyboard.press('Enter')

  await expect(tracked.page.getByRole('status').filter({ hasText: 'применён' })).toBeVisible()
  await expect(tracked.page.locator('p').filter({ hasText: 'Сейчас активен:' })).toContainText(preset)
}

/**
 * Прямая проверка, что внутренняя сессия роли не открывает управляющий API
 * эмулятора: GET /management/api/state с cookie внутренней сессии отклоняется
 * 401 по контракту ErrorResponse. Реальный HTTP-вызов контура эмулятора.
 */
export async function expectManagementApiDeniedForInternalSession(
  sessionToken: string,
): Promise<JsonResult> {
  const result = await withExtraHeaders(
    EMULATOR_URL,
    { Cookie: `${MAIN_SESSION_COOKIE}=${sessionToken}`, Accept: 'application/json' },
    (ctx) => sendJson(ctx, 'GET', '/management/api/state'),
  )
  expectApiError(result, 401, 'UNAUTHORIZED')
  return result
}
