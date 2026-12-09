#!/usr/bin/env node
// WP-06-07: генерация и проверка manifest группы П09–П17
// (e2e/tests/step6/p09-p17/manifest.json) по списку тестов
// `playwright test --list --reporter=json` с конфигом step6-p09-p17.config.ts.
// Маппинг test→проверка повторяет матрицу docs/plan/steps/05-acceptance-traceability.md.
//
// Использование:
//   p09-p17-manifest.mjs <expected-tests.json> <manifest.json>        # записать manifest
//   p09-p17-manifest.mjs --check <expected-tests.json> <manifest.json> # сверить без записи
import { readFileSync, writeFileSync } from 'node:fs'

const checkMode = process.argv[2] === '--check'
const args = checkMode ? process.argv.slice(3) : process.argv.slice(2)
const [expectedPath, manifestPath] = args
if (!expectedPath || !manifestPath) {
  throw new Error(
    `Использование: p09-p17-manifest.mjs [--check] <expected-tests.json> <manifest.json>`,
  )
}

const EXPECTED_TEST_TOTAL = 32

function flattenSuites(suites = []) {
  return suites.flatMap((suite) => [
    ...(suite.specs ?? []),
    ...flattenSuites(suite.suites),
  ])
}

const expectedSpecs = flattenSuites(JSON.parse(readFileSync(expectedPath, 'utf8')).suites)
if (new Set(expectedSpecs.map((spec) => spec.id)).size !== expectedSpecs.length) {
  throw new Error('Повторный Playwright test id в списке тестов')
}

// Правила выбора тестов проверок П09–П17 (как в step5-report.mjs, без П01–П08).
const starts = (spec, file, prefix) => spec.file === file && spec.title.startsWith(prefix)
const rules = [
  {
    check: 'П09',
    specRef: 'docs/spec/06-acceptance-tests.md#п09-неразбираемые-и-неавторизованные-сообщения',
    match: (s) =>
      s.file === 'security/inbound-errors.spec.ts' ||
      starts(s, 'step5/errors-reconciliation/errors-reconciliation.spec.ts', '1. П09'),
  },
  {
    check: 'П10',
    specRef: 'docs/spec/06-acceptance-tests.md#п10-ручное-закрытие-без-внешнего-результата',
    match: (s) =>
      starts(s, 'delivery-ui.spec.ts', 'П10:') ||
      starts(s, 'step5/role-outcomes/role-outcomes.spec.ts', '3. П10') ||
      starts(s, 'integration/corrected-results-reports.spec.ts', '4. П10'),
  },
  {
    check: 'П11',
    specRef: 'docs/spec/06-acceptance-tests.md#п11-поздний-результат-после-ручного-закрытия',
    match: (s) =>
      starts(s, 'delivery-ui.spec.ts', 'П11/П12:') ||
      starts(s, 'integration/corrected-results-reports.spec.ts', '5. П11'),
  },
  {
    check: 'П12',
    specRef: 'docs/spec/06-acceptance-tests.md#п12-дубли-задержки-и-обратный-порядок-результатов',
    match: (s) =>
      starts(s, 'delivery-ui.spec.ts', 'П11/П12:') ||
      starts(s, 'integration/corrected-results-reports.spec.ts', '6. П12') ||
      starts(s, 'step5/duplicates/duplicates.spec.ts', 'П12:'),
  },
  {
    check: 'П13',
    specRef: 'docs/spec/06-acceptance-tests.md#п13-потеря-callback-и-восстановление-сверкой',
    match: (s) =>
      starts(s, 'delivery-resilience.spec.ts', '9. П13') ||
      starts(s, 'step5/errors-reconciliation/errors-reconciliation.spec.ts', '2. П13'),
  },
  {
    check: 'П14',
    specRef: 'docs/spec/06-acceptance-tests.md#п14-одновременные-действия',
    match: (s) => s.file === 'step5/concurrency/p14-concurrency.spec.ts',
  },
  {
    check: 'П15',
    specRef: 'docs/spec/06-acceptance-tests.md#п15-независимость-эмулятора',
    match: (s) => s.file === 'step5/independence/p15-independence.spec.ts',
  },
  {
    check: 'П16',
    specRef: 'docs/spec/06-acceptance-tests.md#п16-история-и-сопоставление-систем',
    match: (s) =>
      s.file === 'step5/history-mapping/history-mapping.spec.ts' ||
      starts(s, 'full-journey/full-journey.spec.ts', '7. Оператор и руководитель'),
  },
  {
    check: 'П17',
    specRef: 'docs/spec/06-acceptance-tests.md#п17-ui-полного-пользовательского-пути',
    match: (s) => starts(s, 'step5/ui-accessibility/ui-accessibility.spec.ts', 'П17:'),
  },
]

const order = ['П09', 'П10', 'П11', 'П12', 'П13', 'П14', 'П15', 'П16', 'П17']
const tests = []
for (const check of order) {
  const rule = rules.find((r) => r.check === check)
  const matched = expectedSpecs
    .filter((spec) => rule.match(spec))
    .sort((a, b) => a.file.localeCompare(b.file) || a.line - b.line)
  for (const spec of matched) {
    tests.push({
      id: `S06-WP06-07-${String(tests.length + 1).padStart(2, '0')}`,
      check: rule.check,
      specRef: rule.specRef,
      playwright: { file: spec.file, line: spec.line, title: spec.title, id: spec.id },
    })
  }
}

const mappedIds = new Set(tests.map((entry) => entry.playwright.id))
const unmapped = expectedSpecs.filter((spec) => !mappedIds.has(spec.id))
if (unmapped.length > 0) {
  throw new Error(
    `Тесты группы вне маппинга П09–П17:\n${unmapped
      .map((spec) => `- ${spec.file}:${spec.line} ${spec.title}`)
      .join('\n')}`,
  )
}
const uniqueIds = new Set(tests.map((entry) => entry.playwright.id))
if (uniqueIds.size !== EXPECTED_TEST_TOTAL) {
  throw new Error(
    `Ожидалось ${EXPECTED_TEST_TOTAL} уникальных тестов группы, сопоставлено ${uniqueIds.size} ` +
      `(записей связи test↔проверка: ${tests.length})`,
  )
}

const manifest = {
  group: 'step6-p09-p17',
  package: 'WP-06-07',
  version: 1,
  generatedFrom: 'playwright test --list --reporter=json --config step6-p09-p17.config.ts',
  config: 'e2e/step6-p09-p17.config.ts',
  runner: 'scripts/e2e/step6/p09-p17-run.sh',
  compose: {
    project: 'secreate-s6-b',
    backendPort: 58380,
    emulatorPort: 58381,
    frontendPort: 58300,
    mainDbPort: 55732,
    emulatorDbPort: 55733,
  },
  selection: {
    note: 'Существующие тесты шага 5 без дублирования; test ID — исходные file+line+title Playwright.',
    grep: ['П(?:09|1[0-7])', 'сопоставляют внешние result/audit ID с внутренней историей$'],
    files: [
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
    ],
  },
  constraints: [
    'П15 (остановка основного приложения) и П14 (гонки) выполняются в собственном последовательном окружении группы: workers=1, retries=0.',
    'Группа не использует общий стек WP-06-06 и не редактирует матрицу шага 5.',
    'П18 и полный П19 этой группой не заявляются.',
  ],
  expectedTestTotal: EXPECTED_TEST_TOTAL,
  tests,
}

const serialized = `${JSON.stringify(manifest, null, 2)}\n`
if (checkMode) {
  const actual = readFileSync(manifestPath, 'utf8')
  if (actual !== serialized) {
    throw new Error(`${manifestPath} не соответствует текущему списку тестов; перегенерируйте manifest`)
  }
  console.log(`manifest актуален: ${tests.length} тестов П09–П17`)
} else {
  writeFileSync(manifestPath, serialized)
  const byCheck = Object.fromEntries(order.map((check) => [check, 0]))
  for (const entry of tests) byCheck[entry.check] += 1
  console.log(
    `manifest записан: ${manifestPath}; всего ${tests.length}: ${order
      .map((check) => `${check}=${byCheck[check]}`)
      .join(', ')}`,
  )
}
