import { defineConfig } from '@playwright/test'

const RESULTS_DIR = process.env.E2E_RESULTS_DIR ?? './test-results'
const PLAYWRIGHT_REPORT_DIR = process.env.E2E_PLAYWRIGHT_REPORT_DIR ?? './playwright-report'

/**
 * E2E Secreate (волна 1D — инфраструктурный smoke; волна 2C — пользовательские
 * сценарии П03 и входов; волна 3D — сбои, перезапуски и восстановление доставки;
 * волна 3E — сквозные UI-сценарии результатов и ручных действий;
 * волна 4D — входящие ошибки, отчёты, ролевая матрица и полный путь ролей;
 * волна 5A/5B — полные П01–П17 и независимый двойной запуск).
 * Окружение поднимает scripts/e2e/run.sh через реальный
 * docker compose; внутри одного проекта тесты идут строго последовательно
 * (workers: 1), потому что управляют общим Compose и сохранёнными томами БД.
 * Независимые проекты с разными портами/томами может запускать run-parallel.sh.
 * Повторный запуск
 * не требует ручной очистки: сценарии используют уникальные UUID на запуск.
 */
export default defineConfig({
  testDir: './tests',
  outputDir: `${RESULTS_DIR}/artifacts`,
  timeout: 240_000,
  globalTimeout: 30 * 60_000,
  expect: { timeout: 15_000 },
  fullyParallel: false,
  workers: 1,
  retries: 0,
  reporter: [
    ['list'],
    ['junit', { outputFile: `${RESULTS_DIR}/junit.xml` }],
    ['json', { outputFile: `${RESULTS_DIR}/results.json` }],
    ['html', { outputFolder: PLAYWRIGHT_REPORT_DIR, open: 'never' }],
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
