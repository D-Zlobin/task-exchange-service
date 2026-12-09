import { defineConfig } from '@playwright/test'

/**
 * E2E Secreate, шаг 6, WP-06-07: консолидированная группа приёмочных проверок
 * П09–П17. Все сценарии — существующие тесты шага 5 (без дублирования
 * реализаций); manifest группы: tests/step6/p09-p17/manifest.json, runner:
 * scripts/e2e/step6/p09-p17-run.sh (Compose project secreate-s6-b, порты
 * backend 58380 / emulator 58381 / frontend 58300 / main-db 55732 /
 * emulator-db 55733).
 *
 * Селекция — точный список файлов (testMatch) плюс grep по заголовкам:
 * в зону П09–П17 входят только тесты с маркерами П09 и П10–П17; единственный
 * тест без такого маркера — full-journey №7 (П16), выбран явным паттерном.
 * П15 (остановка основного приложения) и П14 (гонки) идут в собственном
 * последовательном окружении группы: workers=1, retries=0, без общего
 * стека WP-06-06. П18 и полный П19 этой группой не заявляются.
 */
const RESULTS_DIR = process.env.E2E_RESULTS_DIR ?? './test-results/step6/wp06-07'
const PLAYWRIGHT_REPORT_DIR = process.env.E2E_PLAYWRIGHT_REPORT_DIR ?? `${RESULTS_DIR}/html-report`

const GROUP_FILES = [
  'security/inbound-errors.spec.ts',
  'step5/errors-reconciliation/errors-reconciliation.spec.ts',
  'step5/duplicates/duplicates.spec.ts',
  'step5/concurrency/p14-concurrency.spec.ts',
  'step5/independence/p15-independence.spec.ts',
  'step5/history-mapping/history-mapping.spec.ts',
  'step5/ui-accessibility/ui-accessibility.spec.ts',
  'delivery-ui.spec.ts',
  'step5/role-outcomes/role-outcomes.spec.ts',
  'integration/corrected-results-reports.spec.ts',
  'delivery-resilience.spec.ts',
  'full-journey/full-journey.spec.ts',
]

export default defineConfig({
  testDir: './tests',
  testMatch: GROUP_FILES.map((file) => new RegExp(`(?:^|/)${file.replaceAll('.', '\\.')}$`)),
  grep: [/П(?:09|1[0-7])/, /сопоставляют внешние result\/audit ID с внутренней историей$/],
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
