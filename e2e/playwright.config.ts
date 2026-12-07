import { defineConfig } from '@playwright/test'

/**
 * Базовый инфраструктурный E2E Secreate (WP-01-11).
 * Окружение поднимает scripts/e2e/run.sh через реальный docker compose -p secreate;
 * тесты идут строго последовательно (workers: 1), потому что управляют общим Compose.
 */
export default defineConfig({
  testDir: './tests',
  outputDir: './test-results/artifacts',
  timeout: 120_000,
  globalTimeout: 20 * 60_000,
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
