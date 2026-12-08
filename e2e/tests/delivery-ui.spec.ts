import { randomUUID } from 'node:crypto'
import { expect, test } from '@playwright/test'
import { disposeAll, loginOwnerContext } from './support/api'
import {
  BACKEND_URL,
  CONSOLE_URL,
  INTERNAL_USERS,
  MAIN_UI_URL,
  isConsoleHttpStatus,
  loginInternal,
  loginOwner,
  newTrackedPage,
  type TrackedPage,
} from './support/browser'
import { ALL_SERVICES, compose, ensureServicesUp, waitHealthy, waitHttpGone } from './support/compose'
import { setScenario, waitFor, type ScenarioPreset } from './support/delivery'

const RUN = randomUUID().slice(0, 8)
const FRAGMENT = `E2E-WP0315-${RUN}`

async function selectScenarioThroughUi(owner: TrackedPage, preset: ScenarioPreset): Promise<void> {
  await owner.page.goto(CONSOLE_URL)
  await expect(
    owner.page.getByRole('heading', { level: 1, name: 'Сводная панель эмулятора' }),
  ).toBeVisible()
  const radio = owner.page.getByRole('radio', { name: new RegExp(preset) })
  if (await radio.isChecked()) return
  await radio.check()
  await owner.page.getByRole('button', { name: 'Изменить пресет' }).click()
  await expect(
    owner.page.getByRole('alertdialog', { name: 'Подтверждение смены глобального пресета' }),
  ).toBeVisible()
  await owner.page.getByRole('button', { name: 'Подтвердить смену пресета' }).click()
  await expect(owner.page.getByRole('status').filter({ hasText: 'применён' })).toBeVisible()
  await expect(owner.page.locator('p').filter({ hasText: 'Сейчас активен:' })).toContainText(preset)
}

async function createTaskThroughUi(initiator: TrackedPage, title: string): Promise<string> {
  await initiator.page.goto(new URL('/tasks/new', MAIN_UI_URL).toString())
  await expect(initiator.page).toHaveURL(/\/tasks\/new\?draftId=[0-9a-f-]{36}$/)
  await initiator.page.getByLabel('Название').fill(title)
  await initiator.page.getByLabel('Описание').fill(`${title} — описание`)
  await initiator.page.getByRole('button', { name: 'Создать задание', exact: true }).click()
  await expect(
    initiator.page.getByRole('heading', { level: 2, name: 'Задание создано' }),
  ).toBeVisible({ timeout: 30_000 })
  const href = await initiator.page.getByRole('link', { name: 'Перейти к заданию' }).getAttribute('href')
  expect(href).toMatch(/^\/tasks\/[0-9a-f-]{36}$/)
  return href!.slice('/tasks/'.length)
}

async function openInitiatorCard(initiator: TrackedPage, taskId: string): Promise<void> {
  await initiator.page.goto(new URL(`/tasks/${taskId}`, MAIN_UI_URL).toString())
  await expect(initiator.page.locator('article.task-card')).toBeVisible()
}

async function openOperatorCardThroughRegistry(operator: TrackedPage, title: string): Promise<string> {
  await operator.page.goto(new URL('/operator/tasks', MAIN_UI_URL).toString())
  await operator.page.getByLabel('Поиск по названию и описанию').fill(title)
  await operator.page.getByRole('button', { name: 'Найти', exact: true }).click()
  const link = operator.page.getByRole('link', { name: title, exact: true })
  await expect(link).toBeVisible({ timeout: 30_000 })
  await link.click()
  await expect(operator.page.getByRole('heading', { level: 1, name: title })).toBeVisible()
  const match = operator.page.url().match(/\/operator\/tasks\/([0-9a-f-]{36})$/)
  expect(match).not.toBeNull()
  return match![1]
}

async function closeThroughUi(operator: TrackedPage, reason: string): Promise<void> {
  const form = operator.page.getByRole('form', { name: 'Ручное закрытие задания' })
  if (!(await form.isVisible())) {
    await operator.page.getByRole('button', { name: 'Считать выполненным' }).click()
  }
  await form.getByLabel(/Причина закрытия/).fill(reason)
  const responsePromise = operator.page.waitForResponse(
    (response) => response.url().includes('/manual-close') && response.request().method() === 'POST',
  )
  await form.getByRole('button', { name: 'Подтвердить закрытие' }).click()
  const response = await responsePromise
  expect(response.status(), await response.text()).toBe(200)
}

async function reloadUntil(
  tracked: TrackedPage,
  description: string,
  probe: () => Promise<boolean>,
  timeoutMs = 60_000,
  intervalMs = 500,
): Promise<void> {
  await waitFor(
    description,
    async () => {
      await tracked.page.reload()
      return (await probe()) || null
    },
    { timeoutMs, intervalMs },
  )
}

test.beforeAll(async () => {
  await ensureServicesUp(ALL_SERVICES)
})

test.afterEach(async () => {
  await ensureServicesUp(ALL_SERVICES)
  const owner = await loginOwnerContext()
  try {
    await setScenario(owner, 'NORMAL')
  } finally {
    await disposeAll([owner])
  }
})

test('П05: зелёный приём предшествует фактическому результату, затем payload и история', async ({ browser }) => {
  const owner = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  const initiator = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  const title = `${FRAGMENT} delayed-ui`
  try {
    await loginOwner(owner)
    await selectScenarioThroughUi(owner, 'DELAYED_RESULT_10S')
    await loginInternal(initiator, INTERNAL_USERS.initiator)
    const taskId = await createTaskThroughUi(initiator, title)
    await openInitiatorCard(initiator, taskId)

    const acceptance = initiator.page.getByRole('region', { name: 'Приём задания' })
    const actual = initiator.page.getByRole('region', { name: 'Фактический результат' })
    await reloadUntil(initiator, 'UI показал подтверждение приёма до фактического результата', async () => {
      const accepted = (await acceptance.textContent())?.includes('Приём подтверждён') ?? false
      const waiting = (await actual.textContent())?.includes('Фактический результат ещё не получен') ?? false
      return accepted && waiting
    }, 30_000, 100)
    await expect(initiator.page.locator('.task-status--done')).toHaveText('Выполнено')
    await expect(
      initiator.page.getByRole('region', { name: 'Требуемое действие' }),
    ).toContainText('Действий не требуется')

    await expect(actual).toContainText('Исполнение завершилось успешно', { timeout: 45_000 })
    await expect(actual.locator('pre')).toContainText('"processed": true')
    const history = initiator.page.getByRole('region', { name: 'История задания' })
    await expect(history).toContainText('Задание создано')
    await expect(history).toContainText('Приём подтверждён')
    await expect(history).toContainText('Получен результат')
    owner.assertClean('выбор задержанного пресета')
    initiator.assertClean('П05')
  } finally {
    await Promise.all([owner.page.context().close(), initiator.page.context().close()])
  }
})

test('П08: постоянная ошибка, черновик исправленной копии и ручной retry через UI оператора', async ({ browser }) => {
  const owner = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  const initiator = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  const operator = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401, 409) })
  const title = `${FRAGMENT} permanent-ui`
  try {
    await loginOwner(owner)
    await selectScenarioThroughUi(owner, 'PERMANENT_CONTENT_REJECTION')
    await loginInternal(initiator, INTERNAL_USERS.initiator)
    const taskId = await createTaskThroughUi(initiator, title)
    await openInitiatorCard(initiator, taskId)

    const required = initiator.page.getByRole('region', { name: 'Требуемое действие' })
    await expect(required).toContainText('Требуется исправленная копия', { timeout: 30_000 })
    await expect(initiator.page.locator('.task-status--action')).toHaveText('Требуется моё действие')
    await expect(
      initiator.page.getByRole('region', { name: 'Приём задания' }),
    ).toContainText('Приём ещё не подтверждён')
    await required.getByRole('button', { name: 'Создать исправленную копию' }).click()
    await expect(initiator.page).toHaveURL(/\/tasks\/new\?draftId=[0-9a-f-]{36}$/)
    await expect(initiator.page.getByRole('note')).toContainText(`Исправленная копия задания ${taskId}`)
    await expect(initiator.page.getByLabel('Название')).toHaveValue(title)
    await expect(initiator.page.getByLabel('Описание')).toHaveValue(`${title} — описание`)
    const storedKey = await initiator.page.evaluate(() => {
      const key = Object.keys(localStorage).find((item) => item.includes('initiator-draft'))
      return key ? (JSON.parse(localStorage.getItem(key)!) as { idempotencyKey?: string }).idempotencyKey : null
    })
    expect(storedKey).toMatch(/^[0-9a-f-]{36}$/)

    await loginInternal(operator, INTERNAL_USERS.operator)
    expect(await openOperatorCardThroughRegistry(operator, title)).toBe(taskId)
    const exchange = operator.page.getByRole('region', { name: 'Состояние обмена' })
    await expect(exchange).toContainText('Требует действия')
    await expect(exchange).toContainText('Постоянная ошибка содержимого')
    await expect(exchange).toContainText('Число отправок1')
    await operator.page.waitForTimeout(4_000)
    await expect(exchange).toContainText('Число отправок1')

    await selectScenarioThroughUi(owner, 'NORMAL')
    await operator.page.getByRole('button', { name: 'Повторить', exact: true }).click()
    await expect(exchange).toContainText(/Ожидает результат|Обработка завершена/, { timeout: 30_000 })
    await expect(exchange).toContainText('Приём подтверждён')
    await expect(exchange).toContainText('Число отправок2')
    const operations = operator.page.getByRole('region', { name: 'Операции доставки' })
    await expect(operations.getByRole('list', { name: 'Записи журнала операций' }).locator('li')).toHaveCount(2)
    await expect(operations).toContainText('Постоянный отказ содержимого')
    await expect(operations).toContainText('Принято')
    await expect(operations).toContainText('operation_id:')
    await expect(operations).toContainText('correlation ID:')
    await expect(operator.page.getByRole('button', { name: 'Повторить', exact: true })).toBeDisabled()
    await expect(operator.page.getByRole('button', { name: 'Считать выполненным' })).toBeDisabled()

    owner.assertClean('смена постоянного пресета')
    initiator.assertClean('П08 инициатор')
    operator.assertClean('П08 оператор')
  } finally {
    await Promise.all([
      owner.page.context().close(),
      initiator.page.context().close(),
      operator.page.context().close(),
    ])
  }
})

test('П10: обязательная причина, повторные close и отсутствие выдуманного результата', async ({ browser }) => {
  test.setTimeout(300_000)
  const owner = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  const initiator = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  const operator = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401, 409) })
  const title = `${FRAGMENT} close-ui`
  const reason = `Закрыто оператором в сценарии ${RUN}`
  try {
    await loginOwner(owner)
    await selectScenarioThroughUi(owner, 'UNAVAILABLE')
    await expect(
      owner.page.getByRole('heading', { name: 'Глобальный пресет поведения' }),
    ).toBeVisible()
    await loginInternal(initiator, INTERNAL_USERS.initiator)
    const taskId = await createTaskThroughUi(initiator, title)
    await loginInternal(operator, INTERNAL_USERS.operator)
    expect(await openOperatorCardThroughRegistry(operator, title)).toBe(taskId)

    const exchange = operator.page.getByRole('region', { name: 'Состояние обмена' })
    await expect(exchange).toContainText('Ожидает повтора', { timeout: 30_000 })
    await operator.page.getByRole('button', { name: 'Считать выполненным' }).click()
    let form = operator.page.getByRole('form', { name: 'Ручное закрытие задания' })
    await form.getByRole('button', { name: 'Подтвердить закрытие' }).click()
    await expect(form.getByRole('alert')).toContainText('Укажите причину закрытия')
    await expect(form).toContainText('Ручное закрытие не подделывает факт исполнения')
    await closeThroughUi(operator, reason)
    await expect(exchange).toContainText('Закрыто вручную')
    await expect(exchange).toContainText('Не подтверждён')
    await expect(operator.page.getByRole('button', { name: 'Повторить', exact: true })).toBeDisabled()

    await closeThroughUi(operator, reason)
    await expect(exchange).toContainText(reason)
    await operator.page.getByRole('button', { name: 'Считать выполненным' }).click()
    form = operator.page.getByRole('form', { name: 'Ручное закрытие задания' })
    await form.getByLabel(/Причина закрытия/).fill(`Другая причина ${RUN}`)
    const conflictPromise = operator.page.waitForResponse(
      (response) => response.url().includes('/manual-close') && response.status() === 409,
    )
    await form.getByRole('button', { name: 'Подтвердить закрытие' }).click()
    await conflictPromise
    await expect(form.getByRole('alert')).toBeVisible()
    await expect(exchange).toContainText(reason)

    const operations = operator.page.getByRole('region', { name: 'Операции доставки' })
    const operationItems = operations.getByRole('list', { name: 'Записи журнала операций' }).locator('li')
    await expect(operationItems.first()).toBeVisible()
    const operationsAtClose = await operationItems.count()
    await operator.page.waitForTimeout(4_000)
    await expect(operationItems).toHaveCount(operationsAtClose)

    await openInitiatorCard(initiator, taskId)
    await expect(initiator.page.locator('.task-status--closed')).toHaveText('Закрыто оператором')
    await expect(
      initiator.page.getByRole('region', { name: 'Фактический результат' }),
    ).toContainText('Фактический результат ещё не получен')
    await expect(
      initiator.page.getByRole('region', { name: 'Ручное закрытие' }),
    ).toContainText(reason)
    const history = initiator.page.getByRole('region', { name: 'История задания' })
    await expect(history).toContainText('Ручное закрытие оператором')
    await expect(history.getByText('Ручное закрытие оператором', { exact: true })).toHaveCount(1)
    owner.assertClean('независимая консоль при UNAVAILABLE')
    initiator.assertClean('П10 инициатор')
    operator.assertClean('П10 оператор')
  } finally {
    await Promise.all([
      owner.page.context().close(),
      initiator.page.context().close(),
      operator.page.context().close(),
    ])
  }
})

test('П11/П12: поздний release после close и отдельная команда-дубль видны обеим ролям', async ({ browser }) => {
  test.setTimeout(300_000)
  const owner = await newTrackedPage(browser, { ignoreConsoleError: isConsoleHttpStatus(401) })
  const ignoreStoppedBackend = (message: string) =>
    isConsoleHttpStatus(401)(message) || message.includes('status of 502') || message.includes('net::ERR_')
  const initiator = await newTrackedPage(browser, { ignoreConsoleError: ignoreStoppedBackend })
  const operator = await newTrackedPage(browser, { ignoreConsoleError: ignoreStoppedBackend })
  const title = `${FRAGMENT} late-duplicate-ui`
  const reason = `Ожидание внешнего результата прекращено ${RUN}`
  try {
    await loginOwner(owner)
    await selectScenarioThroughUi(owner, 'MANUAL_RESULT_DELIVERY')
    await loginInternal(initiator, INTERNAL_USERS.initiator)
    const taskId = await createTaskThroughUi(initiator, title)
    await loginInternal(operator, INTERNAL_USERS.operator)
    expect(await openOperatorCardThroughRegistry(operator, title)).toBe(taskId)
    const exchange = operator.page.getByRole('region', { name: 'Состояние обмена' })
    await reloadUntil(operator, 'приём подтверждён, результат сохранён внешним сервисом и ещё не получен', async () => {
      const text = await exchange.textContent()
      return (text?.includes('Приём подтверждён') && text.includes('Ожидает результат')) ?? false
    }, 30_000, 100)
    await closeThroughUi(operator, reason)
    await expect(exchange).toContainText('Закрыто вручную')

    await compose(['stop', 'backend'])
    await waitHttpGone(`${BACKEND_URL}/actuator/health`)
    await owner.page.goto(new URL(`/results?businessTaskId=${taskId}`, CONSOLE_URL).toString())
    await owner.page.getByLabel('Фильтр по businessTaskId').fill(taskId)
    await owner.page.getByRole('button', { name: 'Применить', exact: true }).click()
    const row = await waitFor(
      'сохранённый результат доступен владельцу',
      async () => {
        await owner.page.reload()
        const candidate = owner.page.locator('tbody tr')
        return (await candidate.count()) === 1 ? candidate.first() : null
      },
      { timeoutMs: 60_000 },
    )
    const checkbox = row.getByRole('checkbox')
    const label = await checkbox.getAttribute('aria-label')
    const resultId = label?.replace('Выбрать результат ', '').replace(' к ручной доставке', '')
    expect(resultId).toMatch(/^[0-9a-f-]{36}$/)
    await checkbox.check()
    await owner.page.getByRole('button', { name: 'Подготовить команду доставки (1)' }).click()
    await expect(
      owner.page.getByRole('alertdialog', { name: 'Подтверждение ручной доставки результатов' }),
    ).toContainText(resultId!)

    await compose(['start', 'backend'])
    await waitHealthy(['backend'])
    await ensureServicesUp(['backend', 'frontend'])
    await owner.page.getByRole('button', { name: 'Подтвердить доставку' }).click()
    await expect(
      owner.page.getByRole('status').filter({ hasText: 'Доставлено результатов: 1' }),
    ).toBeVisible({ timeout: 30_000 })

    await reloadUntil(operator, 'поздний результат отображается оператору', async () =>
      (await operator.page.getByRole('region', { name: 'Состояние обмена' }).textContent())?.includes('Успешно') ?? false,
    )
    await expect(
      operator.page.getByRole('region', { name: 'Состояние обмена' }),
    ).toContainText('Закрыто вручную')

    await owner.page.getByRole('button', { name: 'Подготовить команду доставки (1)' }).click()
    await owner.page.getByRole('button', { name: 'Подтвердить доставку' }).click()
    await expect(
      owner.page.getByRole('status').filter({ hasText: 'Доставлено результатов: 1' }),
    ).toBeVisible({ timeout: 30_000 })
    const results = operator.page.getByRole('region', { name: 'Хронология результатов' })
    await reloadUntil(operator, 'дубль результата отображается оператору', async () =>
      (await results.getByRole('list', { name: 'Результаты в порядке получения' }).locator('li').count()) >= 2,
    )
    await expect(results).toContainText('Дубликат')
    await expect(results).toContainText(`result_id: ${resultId}`)
    await expect(results).toContainText('Актуальный результат')

    await openInitiatorCard(initiator, taskId)
    await expect(initiator.page.locator('.task-status--done')).toHaveText('Выполнено')
    await expect(
      initiator.page.getByRole('region', { name: 'Фактический результат' }),
    ).toContainText('Исполнение завершилось успешно')
    await expect(
      initiator.page.getByRole('region', { name: 'Ручное закрытие' }),
    ).toContainText(reason)
    const history = initiator.page.getByRole('region', { name: 'История задания' })
    await expect(history).toContainText('Ручное закрытие оператором')
    await expect(history).toContainText('Получен результат')

    await owner.page.reload()
    await expect(owner.page.locator('tbody tr')).toHaveCount(1)
    await expect(owner.page.locator('tbody tr')).toContainText(resultId!)
    await expect(owner.page.locator('tbody tr').locator('td').nth(8)).toHaveText('2')
    owner.assertClean('П11/П12 владелец')
    initiator.assertClean('П11/П12 инициатор')
    operator.assertClean('П11/П12 оператор')
  } finally {
    await Promise.all([
      owner.page.context().close(),
      initiator.page.context().close(),
      operator.page.context().close(),
    ])
  }
})
