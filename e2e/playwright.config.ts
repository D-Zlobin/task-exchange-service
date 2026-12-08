import { defineConfig } from '@playwright/test'

/**
 * E2E Secreate (волна 1D — инфраструктурный smoke; волна 2C — пользовательские
 * сценарии П03 и входов; волна 3D — сбои, перезапуски и восстановление доставки;
 * волна 3E — сквозные UI-сценарии результатов и ручных действий).
 * Окружение поднимает scripts/e2e/run.sh через реальный
 * docker compose -p secreate; тесты идут строго последовательно (workers: 1),
 * потому что управляют общим Compose и сохранёнными томами БД. Повторный запуск
 * не требует ручной очистки: сценарии используют уникальные UUID на запуск.
 */
export default defineConfig({
  testDir: './tests',
  outputDir: './test-results/artifacts',
  timeout: 240_000,
  globalTimeout: 30 * 60_000,
  expect: { timeout: 15_000 },
  fullyParallel: false,
  workers: 1,
  retries: 0,
  reporter: [
    ['list'],
    ['junit', { outputFile: 'test-results/junit.xml' }],
    ['json', { outputFile: 'test-results/results.json' }],
    ['html', { outputFolder: 'playwright-report', open: 'never' }],
  ],
  use: {
    headless: true,
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
    video: 'retain-on-failure',
    actionTimeout: 30_000,
    navigationTimeout: 45_000,
  },
})
