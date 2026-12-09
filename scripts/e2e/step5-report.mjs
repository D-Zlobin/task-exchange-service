import { readFileSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const [expectedPath, run1Path, run2Path, resultsRoot, documentPath] = process.argv.slice(2)
if (!expectedPath || !run1Path || !run2Path || !resultsRoot || !documentPath) {
  throw new Error(
    'Использование: step5-report.mjs <expected.json> <run-1.json> <run-2.json> <results-root> <matrix.md>',
  )
}

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..')
const MINIMUM_TEST_TOTAL = 94

function flattenSuites(suites = []) {
  return suites.flatMap((suite) => [
    ...(suite.specs ?? []),
    ...flattenSuites(suite.suites),
  ])
}

function readJson(file) {
  return JSON.parse(readFileSync(file, 'utf8'))
}

function indexSpecs(specs) {
  const indexed = new Map()
  for (const spec of specs) {
    if (indexed.has(spec.id)) throw new Error(`Повторный Playwright test id: ${spec.id}`)
    indexed.set(spec.id, spec)
  }
  return indexed
}

function specPassed(spec) {
  return (
    spec.ok === true &&
    spec.tests.length > 0 &&
    spec.tests.every(
      (test) =>
        test.expectedStatus === 'passed' &&
        test.status === 'expected' &&
        test.results.length > 0 &&
        test.results.at(-1).status === 'passed',
    )
  )
}

function specSkipped(spec) {
  return spec.tests.some(
    (test) =>
      test.status === 'skipped' ||
      test.expectedStatus === 'skipped' ||
      test.results.some((result) => result.status === 'skipped'),
  )
}

const expectedSpecs = flattenSuites(readJson(expectedPath).suites)
const expectedById = indexSpecs(expectedSpecs)
if (expectedSpecs.length < MINIMUM_TEST_TOTAL) {
  throw new Error(
    `Обнаружено только ${expectedSpecs.length} тестов; для объединённого набора шага 5 требуется минимум ${MINIMUM_TEST_TOTAL}`,
  )
}

const runs = [
  { label: 'run-1', reportPath: run1Path },
  { label: 'run-2', reportPath: run2Path },
].map((run) => {
  const exitCodePath = path.join(resultsRoot, run.label, 'exit-code.txt')
  const exitCode = Number(readFileSync(exitCodePath, 'utf8').trim())
  const errors = []
  let actualSpecs = []
  let actualById = new Map()
  try {
    actualSpecs = flattenSuites(readJson(run.reportPath).suites)
    actualById = indexSpecs(actualSpecs)
  } catch (error) {
    errors.push(`JSON-отчёт недоступен: ${error.message}`)
  }

  const missing = expectedSpecs.filter((spec) => !actualById.has(spec.id))
  const extra = actualSpecs.filter((spec) => !expectedById.has(spec.id))
  const failed = actualSpecs.filter((spec) => !specPassed(spec))
  const skipped = actualSpecs.filter(specSkipped)
  if (exitCode !== 0) errors.push(`runner завершился с rc=${exitCode}`)
  if (missing.length > 0) errors.push(`отсутствуют результаты ${missing.length} тестов`)
  if (extra.length > 0) errors.push(`обнаружены ${extra.length} внесписковых тестов`)
  if (failed.length > 0) errors.push(`не прошли ${failed.length} тестов`)
  if (skipped.length > 0) errors.push(`пропущены ${skipped.length} тестов`)

  return {
    ...run,
    exitCode,
    actualById,
    total: actualSpecs.length,
    passed: actualSpecs.filter(specPassed).length,
    missing,
    extra,
    failed,
    skipped,
    errors,
    ok: errors.length === 0,
  }
})

const all = (file) => (expectedSpecs.filter((spec) => spec.file === file))
const ref = (file, titlePrefix) => {
  const matches = expectedSpecs.filter(
    (spec) => spec.file === file && spec.title.startsWith(titlePrefix),
  )
  if (matches.length !== 1) {
    throw new Error(`Ожидался один тест ${file} › ${titlePrefix}*, найдено ${matches.length}`)
  }
  return matches
}

const acceptance = [
  {
    id: 'П01',
    scope: 'Только инфраструктурная часть: чистые тома создаёт runner, миграции, health, демонстрационные входы и NORMAL проверяет тест.',
    tests: ref('step5/recovery/recovery.spec.ts', '1. П01'),
    limitation: 'Полный П01 не заявлен: итоговые демонстрационные задания и повторная их подготовка без дублей относятся к шагу 7.',
  },
  {
    id: 'П02',
    scope: 'Анонимный доступ, все разрешения и запреты четырёх ролей через API, реальные браузерные сессии и UI.',
    tests: [
      ...all('security/role-matrix.spec.ts'),
      ...ref('user-journey.spec.ts', '1. Внутренние роли'),
      ...ref('step5/role-outcomes/role-outcomes.spec.ts', '1. П02'),
    ],
  },
  {
    id: 'П03',
    scope: 'Повторный и параллельный ключ, конфликт полей, валидация, восстановление черновика и намеренные одинаковые задания.',
    tests: [
      ...ref('api-regression.spec.ts', '6. Восемь параллельных'),
      ...ref('api-regression.spec.ts', '7. Повтор ключа'),
      ...ref('api-regression.spec.ts', '8. Ошибка валидации'),
      ...ref('api-regression.spec.ts', '9. Новый ключ'),
      ...ref('user-journey.spec.ts', '2. Черновик'),
      ...ref('user-journey.spec.ts', '3. Потеря подтверждения'),
      ...ref('user-journey.spec.ts', '4. Два независимых'),
    ],
  },
  {
    id: 'П04',
    scope: 'Backend остановлен до внешней отправки; очередь, история, операции и исполнение сохраняются после перезапусков обоих приложений.',
    tests: [
      ...ref('delivery-resilience.spec.ts', '1. П04'),
      ...ref('step5/recovery/recovery.spec.ts', '2. П04.6'),
      ...ref('step5/recovery/recovery.spec.ts', '3. П07'),
      ...ref('infrastructure.spec.ts', '5. Restart эмулятора'),
    ],
  },
  {
    id: 'П05',
    scope: 'Подтверждение приёма отделено от факта; результат, payload, JSON/CSV и последующая исправленная ошибка.',
    tests: [
      ...ref('delivery-ui.spec.ts', 'П05:'),
      ...ref('step5/role-outcomes/role-outcomes.spec.ts', '2. П05'),
      ...ref('integration/corrected-results-reports.spec.ts', '1. П05'),
      ...ref('full-journey/full-journey.spec.ts', '1. Инициатор'),
    ],
  },
  {
    id: 'П06',
    scope: 'LOST_RESPONSE_AFTER_EXECUTION: разные operation_id, одно исполнение и восстановление после NORMAL.',
    tests: ref('delivery-resilience.spec.ts', '2. П06'),
  },
  {
    id: 'П07',
    scope: 'UNAVAILABLE и физическая остановка различимы; попытки выше порога, растущие паузы переживают restart, NORMAL восстанавливает обмен.',
    tests: [
      ...ref('delivery-resilience.spec.ts', '3. П07'),
      ...ref('delivery-resilience.spec.ts', '4. Физическая остановка'),
      ...ref('step5/recovery/recovery.spec.ts', '3. П07'),
    ],
  },
  {
    id: 'П08',
    scope: 'Постоянный отказ, остановка автоматических повторов, исправленная копия, ручной retry и одновременные приём/требуемое действие.',
    tests: [
      ...ref('delivery-resilience.spec.ts', '6. Постоянный 422'),
      ...ref('delivery-ui.spec.ts', 'П08:'),
      ...ref('integration/corrected-results-reports.spec.ts', '2. П08'),
      ...ref('integration/corrected-results-reports.spec.ts', '3. П08'),
      ...ref('full-journey/full-journey.spec.ts', '2. Инициатор'),
    ],
  },
  {
    id: 'П09',
    scope: 'Повреждённые, неаутентифицированные и неизвестные сообщения, sanitized payload, reprocess/resolve, read-only MANAGER и восстановление без SQL.',
    tests: [
      ...all('security/inbound-errors.spec.ts'),
      ...ref('step5/errors-reconciliation/errors-reconciliation.spec.ts', '1. П09'),
    ],
  },
  {
    id: 'П10',
    scope: 'Причина и идемпотентность close, конфликт другой причины, запрет retry, отсутствие выдуманного факта и запрет действий при актуальном успехе.',
    tests: [
      ...ref('delivery-ui.spec.ts', 'П10:'),
      ...ref('step5/role-outcomes/role-outcomes.spec.ts', '3. П10'),
      ...ref('integration/corrected-results-reports.spec.ts', '4. П10'),
    ],
  },
  {
    id: 'П11',
    scope: 'Поздний успех после close принят, отчёт обновлён, признак закрытия и append-only история сохранены.',
    tests: [
      ...ref('delivery-ui.spec.ts', 'П11/П12:'),
      ...ref('integration/corrected-results-reports.spec.ts', '5. П11'),
    ],
  },
  {
    id: 'П12',
    scope: 'Намеренный дубль result_id, исправленный результат с ранним occurredAt, порядок получения, отчёты и неизменность внешних журналов.',
    tests: [
      ...ref('delivery-ui.spec.ts', 'П11/П12:'),
      ...ref('integration/corrected-results-reports.spec.ts', '6. П12'),
      ...ref('step5/duplicates/duplicates.spec.ts', 'П12:'),
    ],
  },
  {
    id: 'П13',
    scope: 'MANUAL_RESULT_DELIVERY без callback, автоматическая и ручная сверка, курсор, повтор без неконтролируемых эффектов и разрешение finding.',
    tests: [
      ...ref('delivery-resilience.spec.ts', '9. П13'),
      ...ref('step5/errors-reconciliation/errors-reconciliation.spec.ts', '2. П13'),
    ],
  },
  {
    id: 'П14',
    scope: 'Серии гонок create/retry/close/callback/reconciliation и финальный свип lost update, дублей и невозможных состояний.',
    tests: all('step5/concurrency/p14-concurrency.spec.ts'),
  },
  {
    id: 'П15',
    scope: 'Несколько операций и одно исполнение, неизменность журналов, независимая консоль, restart без основного приложения и отсутствие fallback.',
    tests: all('step5/independence/p15-independence.spec.ts'),
  },
  {
    id: 'П16',
    scope: 'Пооперационные correlation/result links, авторы ручных действий, три роли и append-only внешний аудит в API и UI.',
    tests: [
      ...all('step5/history-mapping/history-mapping.spec.ts'),
      ...ref('full-journey/full-journey.spec.ts', '7. Оператор и руководитель'),
    ],
  },
  {
    id: 'П17',
    scope: 'Единый полный UI-путь четырёх ролей на 1280×800 px, клавиатура, polling и состояния загрузки/пусто/ошибка/action.',
    tests: ref('step5/ui-accessibility/ui-accessibility.spec.ts', 'П17:'),
  },
]

function markdownEscape(value) {
  return value.replaceAll('|', '\\|').replaceAll('\n', ' ')
}

function relativeLink(fromFile, targetFile) {
  return path.relative(path.dirname(fromFile), targetFile).split(path.sep).join('/')
}

function testList(specs) {
  return specs
    .map((spec) => {
      const source = path.join(ROOT, 'e2e', 'tests', spec.file)
      const link = relativeLink(documentPath, source)
      const location = `${spec.file}:${spec.line}`
      return `[${location}](${link}#L${spec.line}) ${markdownEscape(spec.title)}`
    })
    .join('<br>')
}

function acceptanceStatus(run, specs) {
  return specs.every((spec) => {
    const actual = run.actualById.get(spec.id)
    return actual !== undefined && specPassed(actual)
  })
    ? 'passed'
    : 'failed'
}

const generatedAt = new Date().toISOString()
const runTable = runs
  .map((run) => {
    const artifacts = [
      `[run.log](${relativeLink(documentPath, path.join(resultsRoot, run.label, 'run.log'))})`,
      `[results.json](${relativeLink(documentPath, run.reportPath)})`,
      `[junit.xml](${relativeLink(documentPath, path.join(resultsRoot, run.label, 'junit.xml'))})`,
      `[HTML](${relativeLink(documentPath, path.join(resultsRoot, run.label, 'html-report', 'index.html'))})`,
      `[Compose](${relativeLink(documentPath, path.join(resultsRoot, run.label, 'compose-diagnostics.log'))})`,
    ].join(' · ')
    return `| ${run.label} | ${run.ok ? 'passed' : 'failed'} | ${run.exitCode} | ${run.passed}/${expectedSpecs.length} | ${run.skipped.length} | ${artifacts} |`
  })
  .join('\n')

const acceptanceTable = acceptance
  .map((item) => {
    const limitation = item.limitation ? ` **Ограничение:** ${item.limitation}` : ''
    return `| ${item.id} | ${markdownEscape(item.scope)}${markdownEscape(limitation ?? '')} | ${testList(item.tests)} | ${acceptanceStatus(runs[0], item.tests)} | ${acceptanceStatus(runs[1], item.tests)} |`
  })
  .join('\n')

const failureDetails = runs
  .filter((run) => !run.ok)
  .map((run) => {
    const details = [
      ...run.errors,
      ...run.missing.map((spec) => `missing: ${spec.file} › ${spec.title}`),
      ...run.extra.map((spec) => `extra: ${spec.file} › ${spec.title}`),
      ...run.failed.map((spec) => `failed: ${spec.file} › ${spec.title}`),
      ...run.skipped.map((spec) => `skipped: ${spec.file} › ${spec.title}`),
    ]
    return `### ${run.label}\n\n${details.map((detail) => `- ${detail}`).join('\n')}`
  })
  .join('\n\n')

const document = `# Матрица трассируемости шага 5

Сформировано: ${generatedAt}, пакет WP-05-09. Файл создаётся автоматически командой \`bash scripts/e2e/run-step5.sh\` из исходных Playwright JSON-отчётов; ручного редактирования результатов нет.

Команда последовательно запускает весь обнаруженный Playwright-набор на двух независимых Compose-проектах \`secreate-s5-r1\` и \`secreate-s5-r2\`. Перед каждым запуском удаляются только контейнеры, сеть и тома точного выделенного проекта, поэтому обе PostgreSQL начинают с чистых томов. Порты, тома и каталоги результатов различны. Внутри каждого проекта тесты последовательны, без повторов и скрытых пропусков.

## Итог двойного запуска

Минимально необходимый объём объединённого состояния шага 5 — ${MINIMUM_TEST_TOTAL} тестов; фактически обнаружено ${expectedSpecs.length}. Результат считается зелёным только при rc=0, совпадении набора с предварительным \`playwright test --list --reporter=json\`, прохождении каждого теста и нуле пропусков.

| Запуск | Итог | rc runner | Пройдено | Пропущено | Исходные результаты и журналы |
| --- | --- | ---: | ---: | ---: | --- |
${runTable}

Trace, screenshot и video сохраняются Playwright при дефекте в каталоге \`artifacts/\` соответствующего запуска. Compose-файл содержит фактические состояния контейнеров и журналы обоих приложений до очистки.

## Покрытие П01–П17

Идентификатор теста — его исходный файл, строка и полное название в Playwright. Статус строки вычисляется по всем перечисленным тестам отдельно для каждого прогона.

| Проверка | Сценарий и границы | Автоматические тесты | run-1 | run-2 |
| --- | --- | --- | --- | --- |
${acceptanceTable}

Ручные дополнения: нет. Все перечисленные сценарии используют реальные HTTP, Chromium, Docker Compose и PostgreSQL; SQL в независимых проверках применяется только для чтения либо для специально обозначенного теста атомарности и не заменяет пользовательские действия.

Полный П01 не отмечен: подготовка итоговых демонстрационных заданий и повторная подготовка без дублей остаются в шаге 7. П18 (5000 заданий и нагрузка) и П19 (полный финальный регрессионный комплект) этим запуском не заявляются.
${failureDetails ? `\n## Дефекты и расхождения\n\n${failureDetails}\n` : '\n## Дефекты и расхождения\n\nНепроверенных шагов и расхождений нет: оба полных запуска зелёные, скрытых пропусков нет.\n'}`

writeFileSync(documentPath, document)
writeFileSync(
  path.join(resultsRoot, 'summary.json'),
  `${JSON.stringify(
    {
      generatedAt,
      minimumTestTotal: MINIMUM_TEST_TOTAL,
      expectedTestTotal: expectedSpecs.length,
      runs: runs.map((run) => ({
        label: run.label,
        ok: run.ok,
        exitCode: run.exitCode,
        total: run.total,
        passed: run.passed,
        missing: run.missing.map((spec) => spec.id),
        extra: run.extra.map((spec) => spec.id),
        failed: run.failed.map((spec) => spec.id),
        skipped: run.skipped.map((spec) => spec.id),
        errors: run.errors,
      })),
      acceptance: acceptance.map((item) => ({
        id: item.id,
        run1: acceptanceStatus(runs[0], item.tests),
        run2: acceptanceStatus(runs[1], item.tests),
      })),
    },
    null,
    2,
  )}\n`,
)

for (const run of runs) {
  console.log(
    `${run.label}: ${run.ok ? 'passed' : 'failed'}, ${run.passed}/${expectedSpecs.length}, skipped=${run.skipped.length}, rc=${run.exitCode}`,
  )
  for (const error of run.errors) console.error(`${run.label}: ${error}`)
}
console.log(`Матрица: ${documentPath}`)
if (runs.some((run) => !run.ok)) process.exitCode = 1
