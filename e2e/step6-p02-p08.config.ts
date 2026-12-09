import { readFileSync } from 'node:fs'
import path from 'node:path'
import { defineConfig } from '@playwright/test'

/**
 * WP-06-06 (шаг 6, волна 6A): консолидированная Playwright-группа П02–П08.
 *
 * Группа НЕ содержит собственных spec-реализаций: выбор строится по manifest
 * (e2e/tests/step6/p02-p08/manifest.json), который повторяет точные
 * file/line/title mappings матрицы трассируемости шага 5
 * (docs/plan/steps/05-acceptance-traceability.md) для П02–П08 плюс один
 * инфраструктурный prereq (recovery.spec.ts:118, доступная часть П01 — полный
 * П01 здесь не заявлен). Test IDs остаются исходными file+title.
 *
 * Выделенное окружение поднимает scripts/e2e/step6/p02-p08-run-twice.sh:
 * Compose project secreate-s6-a, порты backend/emulator/frontend/main-db/
 * emulator-db 58280/58281/58200/55632/55633, результаты —
 * e2e/test-results/step6/wp06-06/. Тесты идут строго последовательно
 * (workers: 1), без повторов и скрытых пропусков.
 */

// Конфиг транспилируется Playwright в CJS: используем __dirname вместо import.meta.
declare const __dirname: string
const HERE = __dirname

const RESULTS_DIR = process.env.E2E_RESULTS_DIR ?? './test-results'
const PLAYWRIGHT_REPORT_DIR = process.env.E2E_PLAYWRIGHT_REPORT_DIR ?? './playwright-report'

interface ManifestEntry {
  file: string
  title: string
}

const manifest = JSON.parse(
  readFileSync(path.join(HERE, 'tests/step6/p02-p08/manifest.json'), 'utf8'),
) as { tests: ManifestEntry[] }

const escapeRegExp = (value: string) => value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
const groupTitles = manifest.tests.map((entry) => escapeRegExp(entry.title))
// Playwright сопоставляет grep с полным заголовком, у которого есть служебный
// префикс, поэтому якорь только в конце; точность набора контролирует
// p02-p08-verify.mjs (равенство --list и manifest).
const GROUP_GREP = new RegExp(`(?:${groupTitles.join('|')})$`)

const GROUP_FILES = [...new Set(manifest.tests.map((entry) => entry.file))]

export default defineConfig({
  testDir: './tests',
  testMatch: GROUP_FILES,
  grep: GROUP_GREP,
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
