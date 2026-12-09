#!/usr/bin/env node
import { existsSync, readdirSync, readFileSync, writeFileSync } from 'node:fs'
import net from 'node:net'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..')
const [command, ...args] = process.argv.slice(2)

function readJson(file) {
  return JSON.parse(readFileSync(file, 'utf8'))
}

function writeJson(file, value) {
  writeFileSync(file, `${JSON.stringify(value, null, 2)}\n`)
}

function relative(file) {
  return path.relative(ROOT, path.resolve(file)).split(path.sep).join('/')
}

function flattenSuites(suites = []) {
  return suites.flatMap((suite) => [...(suite.specs ?? []), ...flattenSuites(suite.suites)])
}

function specPassed(spec) {
  return (
    spec.ok === true &&
    spec.tests.length > 0 &&
    spec.tests.every(
      (test) =>
        test.expectedStatus === 'passed' &&
        test.status === 'expected' &&
        test.results.length === 1 &&
        test.results[0].status === 'passed',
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

function failUsage(message) {
  throw new Error(`${command}: ${message}`)
}

if (command === 'ports') {
  const servers = await Promise.all(
    Array.from({ length: 5 }, () =>
      new Promise((resolve, reject) => {
        const server = net.createServer()
        server.unref()
        server.on('error', reject)
        server.listen(0, '127.0.0.1', () => resolve(server))
      }),
    ),
  )
  const ports = servers.map((server) => server.address().port)
  await Promise.all(servers.map((server) => new Promise((resolve) => server.close(resolve))))
  if (new Set(ports).size !== 5) throw new Error('Не удалось выделить пять разных портов')
  console.log(ports.join(' '))
} else if (command === 'metadata') {
  const [runDir, runId, project, backendPort, emulatorPort, frontendPort, mainDbPort, emulatorDbPort, head, startedAt] = args
  if (!startedAt) failUsage('недостаточно аргументов')
  writeJson(path.join(runDir, 'run-metadata.json'), {
    schemaVersion: 1,
    profile: 'available-p19',
    runId,
    composeProject: project,
    ports: {
      backend: Number(backendPort),
      emulator: Number(emulatorPort),
      frontend: Number(frontendPort),
      mainDb: Number(mainDbPort),
      emulatorDb: Number(emulatorDbPort),
    },
    gitHead: head,
    startedAt,
    retries: 0,
    limitations: [
      'Полный П01 с итоговыми демонстрационными заданиями относится к шагу 7.',
      'П18 с 5000 заданиями и нагрузкой относится к шагу 7.',
      'Полный П19 не заявляется до двух независимых прогонов и подключения П01/П18.',
    ],
  })
} else if (command === 'surefire') {
  const [reportsDir, outputPath, category, minimumRaw, requiredRaw = ''] = args
  if (!category || !minimumRaw) failUsage('нужны reportsDir, output, category, minimum')
  const minimum = Number(minimumRaw)
  const requiredPackages = requiredRaw.split(',').filter(Boolean)
  const errors = []
  const suites = []
  const files = existsSync(reportsDir)
    ? readdirSync(reportsDir).filter((file) => /^TEST-.*\.xml$/.test(file)).sort()
    : []
  if (files.length === 0) errors.push(`Surefire XML не найдены: ${reportsDir}`)
  for (const file of files) {
    const xml = readFileSync(path.join(reportsDir, file), 'utf8')
    const tag = xml.match(/<testsuite\b[^>]*>/)?.[0]
    if (!tag) {
      errors.push(`Нет testsuite в ${file}`)
      continue
    }
    const attributes = Object.fromEntries(
      [...tag.matchAll(/([\w.-]+)="([^"]*)"/g)].map((match) => [match[1], match[2]]),
    )
    const total = Number(attributes.tests)
    const failures = Number(attributes.failures)
    const testErrors = Number(attributes.errors)
    const skipped = Number(attributes.skipped)
    suites.push({
      file,
      name: attributes.name,
      total,
      passed: total - failures - testErrors - skipped,
      failures,
      errors: testErrors,
      skipped,
    })
  }
  const totals = suites.reduce(
    (sum, suite) => ({
      total: sum.total + suite.total,
      passed: sum.passed + suite.passed,
      failures: sum.failures + suite.failures,
      errors: sum.errors + suite.errors,
      skipped: sum.skipped + suite.skipped,
    }),
    { total: 0, passed: 0, failures: 0, errors: 0, skipped: 0 },
  )
  if (totals.total < minimum) errors.push(`Тестов ${totals.total}, обязательный минимум ${minimum}`)
  if (totals.failures !== 0 || totals.errors !== 0) errors.push('Есть failures/errors')
  if (totals.skipped !== 0) errors.push(`Пропущено тестов: ${totals.skipped}`)
  for (const required of requiredPackages) {
    if (!suites.some((suite) => suite.name?.startsWith(required))) {
      errors.push(`Обязательный пакет не найден: ${required}`)
    }
  }
  const summary = {
    category,
    engine: 'surefire',
    ...totals,
    minimum,
    suites,
    source: relative(reportsDir),
    errors,
    ok: errors.length === 0,
  }
  writeJson(outputPath, summary)
  console.log(`${category}: ${totals.passed}/${totals.total}, skipped=${totals.skipped}, ok=${summary.ok}`)
  if (!summary.ok) process.exitCode = 1
} else if (command === 'vitest') {
  const [resultsPath, outputPath, category, minimumRaw] = args
  if (!minimumRaw) failUsage('нужны results.json, output, category, minimum')
  const minimum = Number(minimumRaw)
  const errors = []
  let report = null
  try {
    report = readJson(resultsPath)
  } catch (error) {
    errors.push(`Vitest JSON недоступен: ${error.message}`)
  }
  const total = report?.numTotalTests ?? 0
  const passed = report?.numPassedTests ?? 0
  const failed = report?.numFailedTests ?? 0
  const skipped = (report?.numPendingTests ?? 0) + (report?.numTodoTests ?? 0)
  if (!report) errors.push('Нет исходного отчёта Vitest')
  if (total < minimum) errors.push(`Тестов ${total}, обязательный минимум ${minimum}`)
  if (passed !== total || failed !== 0 || report?.success !== true) errors.push('Не все тесты прошли')
  if (skipped !== 0) errors.push(`Пропущено/todo: ${skipped}`)
  const summary = {
    category,
    engine: 'vitest',
    total,
    passed,
    failed,
    skipped,
    minimum,
    source: relative(resultsPath),
    errors,
    ok: errors.length === 0,
  }
  writeJson(outputPath, summary)
  console.log(`${category}: ${passed}/${total}, skipped=${skipped}, ok=${summary.ok}`)
  if (!summary.ok) process.exitCode = 1
} else if (command === 'e2e') {
  const [expectedPath, runDir, outputPath] = args
  if (!outputPath) failUsage('нужны expected.json, run-dir, output')
  const errors = []
  const expectedSpecs = flattenSuites(readJson(expectedPath).suites)
  if (expectedSpecs.length < 94) errors.push(`Обнаружено ${expectedSpecs.length} E2E, минимум 94`)
  const expectedById = new Map(expectedSpecs.map((spec) => [spec.id, spec]))
  if (expectedById.size !== expectedSpecs.length) errors.push('Дубли test id в --list')
  let actualSpecs = []
  let stats = null
  try {
    const report = readJson(path.join(runDir, 'results.json'))
    actualSpecs = flattenSuites(report.suites)
    stats = report.stats
  } catch (error) {
    errors.push(`Playwright JSON недоступен: ${error.message}`)
  }
  const actualById = new Map(actualSpecs.map((spec) => [spec.id, spec]))
  const missing = expectedSpecs.filter((spec) => !actualById.has(spec.id))
  const extra = actualSpecs.filter((spec) => !expectedById.has(spec.id))
  const failed = actualSpecs.filter((spec) => !specPassed(spec))
  const skipped = actualSpecs.filter(specSkipped)
  const exitCodePath = path.join(runDir, 'exit-code.txt')
  const exitCode = existsSync(exitCodePath) ? Number(readFileSync(exitCodePath, 'utf8').trim()) : null
  if (exitCode !== 0) errors.push(`E2E runner rc=${exitCode}`)
  if (missing.length) errors.push(`Отсутствуют результаты: ${missing.length}`)
  if (extra.length) errors.push(`Внесписковые результаты: ${extra.length}`)
  if (failed.length) errors.push(`Не прошли/повторялись: ${failed.length}`)
  if (skipped.length) errors.push(`Пропущено: ${skipped.length}`)
  if (stats?.flaky) errors.push(`Flaky: ${stats.flaky}`)

  const early = readJson(path.join(ROOT, 'e2e/tests/step6/p02-p08/manifest.json'))
  const late = readJson(path.join(ROOT, 'e2e/tests/step6/p09-p17/manifest.json'))
  const entries = [
    ...early.tests.map((entry) => ({
      file: entry.file,
      title: entry.title,
      acceptance: entry.kind === 'infra-prereq' ? 'П01' : entry.acceptance.slice(0, 3),
    })),
    ...late.tests.map((entry) => ({
      file: entry.playwright.file,
      title: entry.playwright.title,
      acceptance: entry.check,
    })),
  ]
  const acceptance = {}
  for (const id of ['П01', ...Array.from({ length: 16 }, (_, index) => `П${String(index + 2).padStart(2, '0')}`)]) {
    const mapped = entries.filter((entry) => entry.acceptance === id)
    if (mapped.length === 0) {
      acceptance[id] = 'missing'
      errors.push(`Нет E2E-привязки для ${id}`)
      continue
    }
    const notPassed = mapped.filter((entry) => {
      const expected = expectedSpecs.find((spec) => spec.file === entry.file && spec.title === entry.title)
      return !expected || !specPassed(actualById.get(expected.id) ?? {})
    })
    acceptance[id] = notPassed.length === 0 ? 'passed' : 'failed'
    if (notPassed.length) errors.push(`${id}: не прошли привязанные тесты ${notPassed.length}`)
  }
  const passed = actualSpecs.filter(specPassed).length
  const summary = {
    category: 'e2e',
    engine: 'playwright',
    total: actualSpecs.length,
    passed,
    failed: failed.length,
    skipped: skipped.length,
    minimum: 94,
    exitCode,
    acceptance,
    stats,
    missing: missing.map((spec) => spec.id),
    extra: extra.map((spec) => spec.id),
    failedIds: failed.map((spec) => spec.id),
    source: relative(path.join(runDir, 'results.json')),
    errors,
    ok: errors.length === 0,
  }
  writeJson(outputPath, summary)
  console.log(`e2e: ${passed}/${actualSpecs.length}, skipped=${skipped.length}, ok=${summary.ok}`)
  if (!summary.ok) process.exitCode = 1
} else if (command === 'finalize') {
  const [runDir, exitCodeRaw, currentCategory, cleanupCodeRaw] = args
  if (!cleanupCodeRaw) failUsage('нужны run-dir, exit-code, current-category, cleanup-code')
  const runnerExitCode = Number(exitCodeRaw)
  const cleanupExitCode = Number(cleanupCodeRaw)
  const metadata = readJson(path.join(runDir, 'run-metadata.json'))
  const readSummary = (name) => {
    const file = path.join(runDir, name, 'summary.json')
    return existsSync(file) ? readJson(file) : null
  }
  const unit = readSummary('backend-unit')
  const api = readSummary('backend-api')
  const emulator = readSummary('emulator')
  const spa = readSummary('frontend-spa')
  const consoleSummary = readSummary('frontend-console')
  const e2e = readSummary('e2e')
  const frontend = spa && consoleSummary
    ? {
        ok: spa.ok && consoleSummary.ok,
        total: spa.total + consoleSummary.total,
        passed: spa.passed + consoleSummary.passed,
        skipped: spa.skipped + consoleSummary.skipped,
        children: { spa, console: consoleSummary },
      }
    : null
  const categories = [
    { id: 'unit', summary: unit },
    { id: 'api-concurrency', summary: api },
    { id: 'emulator-db', summary: emulator },
    { id: 'frontend', summary: frontend },
    { id: 'e2e', summary: e2e },
  ].map((category) => ({
    id: category.id,
    status: category.summary?.ok ? 'passed' : category.summary ? 'failed' : 'missing',
    total: category.summary?.total ?? 0,
    passed: category.summary?.passed ?? 0,
    skipped: category.summary?.skipped ?? 0,
  }))
  const ok =
    runnerExitCode === 0 &&
    cleanupExitCode === 0 &&
    categories.every((category) => category.status === 'passed')
  const manifest = {
    ...metadata,
    finishedAt: new Date().toISOString(),
    runnerExitCode,
    cleanupExitCode,
    stoppedAtCategory: currentCategory,
    categories,
    categoryDetails: { unit, api, emulator, frontend, e2e },
    acceptance: e2e?.acceptance ?? {},
    repeatability: {
      status: 'pending-second-run',
      requirement: 'Независимый второй чистый запуск с теми же обязательными test counts.',
    },
    pending: [
      { id: 'П01-full', reason: 'Итоговые демонстрационные задания и повторная подготовка — шаг 7.' },
      { id: 'П18', reason: '5000 заданий и нагрузочный профиль — шаг 7.' },
      { id: 'П19-full', reason: 'Требуются полный П01, П18 и финальный регресс.' },
    ],
    ok,
  }
  writeJson(path.join(runDir, 'manifest.json'), manifest)
  const rows = categories
    .map((category) => `| ${category.id} | ${category.status} | ${category.passed}/${category.total} | ${category.skipped} |`)
    .join('\n')
  writeFileSync(
    path.join(runDir, 'SUMMARY.md'),
    `# Доступный регрессионный профиль П19\n\n` +
      `Run ID: \`${metadata.runId}\`  \nGit HEAD: \`${metadata.gitHead}\`  \n` +
      `Итог: **${ok ? 'passed' : 'failed'}**, runner rc=${runnerExitCode}, cleanup rc=${cleanupExitCode}.\n\n` +
      `| Категория | Статус | Пройдено | Пропущено |\n| --- | --- | ---: | ---: |\n${rows}\n\n` +
      `Повторяемость: pending-second-run. Полный П01, П18 и полный П19 остаются открытыми.\n`,
  )
  console.log(`manifest: ${path.join(runDir, 'manifest.json')}, ok=${ok}`)
  if (!ok) process.exitCode = 1
} else {
  throw new Error(`Неизвестная команда: ${command}`)
}
