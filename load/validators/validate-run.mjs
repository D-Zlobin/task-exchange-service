#!/usr/bin/env node
// Валидатор исходных результатов прогона П18 (post-processing к k6, не
// заменяет WP-07-07): независимо пересчитывает метрики из НЕИЗМЕНЁННОГО
// raw JSON (k6 --out json) и проверяет:
//   - файлы прогона и нулевой код выхода k6;
//   - ровно 20 измеряемых VU с распределением ролей 14/4/2;
//   - ролевое расписание 60/30/10 по ФАКТИЧЕСКИМ тегам category (импорт
//     расписания из load/k6/accounts.js — единый источник): гистограмма
//     категорий каждого VU точно равна расписанию его роли для N итераций,
//     гистограмма полных блоков по 70 итераций даёт ровно 60/30/10, агрегат
//     с учётом неполного остатка — в допуске ±1 п.п.;
//   - каждая плановая итерация выполнена ровно одним HTTP-намерением
//     (сетевые retry create не считаются дополнительными намеренными
//     операциями: учёт — один sample на намерение, попытки видны только в
//     штатных метриках k6);
//   - ключи идемпотентности: новый UUID-ключ и draftId на каждое создание,
//     повтор ключа только при сетевой ошибке и с неизменным телом;
//   - долю ошибок API < 1% и p95 (read ≤ 500 мс, create ≤ 1000 мс,
//     history ≤ 500 мс) пересчётом из raw samples;
//   - измерительное окно (для mode=p18 — полные 15 минут);
//   - environment manifest и dataset counts.
// Все числа публикуются в verdict.json; выход 0 — все проверки пройдены.
//
// Usage: node load/validators/validate-run.mjs <run-dir>

import { readFileSync, writeFileSync, existsSync } from 'node:fs';
import { resolve } from 'node:path';
import { validateManifest } from './validate-manifest.mjs';
import { ROLE_PATTERNS, PATTERN_LENGTH, TOTAL_VUS, patternHistogram } from '../k6/accounts.js';

const runDir = resolve(process.argv[2] || '.');
const failures = [];
const notes = [];
const fail = (msg) => failures.push(msg);
const note = (msg) => notes.push(msg);

function readJson(path, required) {
  if (!existsSync(path)) {
    if (required) fail(`missing file: ${path}`);
    return null;
  }
  try {
    return JSON.parse(readFileSync(path, 'utf8'));
  } catch (e) {
    fail(`unreadable JSON: ${path}: ${e.message}`);
    return null;
  }
}

const config = readJson(resolve(runDir, 'run-config.json'), true);
const mode = config?.mode || 'p18';
const manifest = readJson(resolve(runDir, 'environment-manifest.json'), mode === 'p18');
const timeBounds = readJson(resolve(runDir, 'time-bounds.json'), false);
const summary = readJson(resolve(runDir, 'summary.json'), true);
const k6ExitRaw = existsSync(resolve(runDir, 'k6-exit-code.txt'))
  ? readFileSync(resolve(runDir, 'k6-exit-code.txt'), 'utf8').trim()
  : null;
if (k6ExitRaw === null) fail('missing file: k6-exit-code.txt');
const k6ExitCode = Number(k6ExitRaw);
if (k6ExitCode !== 0) fail(`k6 exit code is ${k6ExitCode} (expected 0)`);

const expectedMeasure = config?.profile?.measureDuration || '15m';

// --- raw JSONL --------------------------------------------------------------
const rawPath = resolve(runDir, 'raw-metrics.jsonl');
const points = {
  p18_scheduled_ops: [],
  p18_measured_requests: [],
  p18_measured_errors: [],
  p18_read_duration: [],
  p18_create_duration: [],
  p18_history_report_duration: [],
  p18_confirmed_creates: [],
  http_reqs: [],
  http_req_failed: [],
};
if (!existsSync(rawPath)) {
  fail('missing file: raw-metrics.jsonl');
} else {
  const lines = readFileSync(rawPath, 'utf8').split('\n');
  for (const line of lines) {
    if (line.length === 0) continue;
    let obj;
    try {
      obj = JSON.parse(line);
    } catch (e) {
      fail('raw-metrics.jsonl contains an unparseable line (file must stay immutable k6 JSON)');
      break;
    }
    if (obj.type !== 'Point') continue;
    const bucket = points[obj.metric];
    if (bucket) bucket.push({ time: Date.parse(obj.data.time), value: obj.data.value, tags: obj.data.tags || {} });
  }
}

const inWindow = (p) => p.tags.window === 'measure';
const scheduled = points.p18_scheduled_ops.filter(inWindow);
const measured = points.p18_measured_requests.filter(inWindow);
const errors = points.p18_measured_errors.filter(inWindow);

if (measured.length === 0) fail('no measured requests with window=measure in raw output');

// --- роли 14/4/2 -------------------------------------------------------------
const vuRole = new Map();
for (const p of measured) {
  const vu = p.tags.vu;
  if (!vuRole.has(vu)) vuRole.set(vu, p.tags.role);
  else if (vuRole.get(vu) !== p.tags.role) fail(`vu ${vu} has inconsistent role tags`);
}
const roleCounts = { INITIATOR: 0, OPERATOR: 0, MANAGER: 0 };
const measuredVus = [...vuRole.keys()];
for (const vu of measuredVus) roleCounts[vuRole.get(vu)] = (roleCounts[vuRole.get(vu)] || 0) + 1;
if (measuredVus.length !== 20) fail(`measured window has ${measuredVus.length} VU, expected 20`);
if (roleCounts.INITIATOR !== 14 || roleCounts.OPERATOR !== 4 || roleCounts.MANAGER !== 2) {
  fail(`role distribution is ${roleCounts.INITIATOR}/${roleCounts.OPERATOR}/${roleCounts.MANAGER}, expected 14/4/2`);
}

// --- ролевое расписание 60/30/10 по фактическим category ----------------------
// Измеренные запросы ведут себя как намеренные операции (один sample на
// итерацию VU, retry-create не добавляют sample); category фактическая.
function perVuCounts(samples) {
  const byVu = new Map();
  for (const p of samples) {
    const key = p.tags.vu;
    if (!byVu.has(key)) byVu.set(key, {});
    const cats = byVu.get(key);
    const cat = p.tags.category;
    cats[cat] = (cats[cat] || 0) + 1;
  }
  return byVu;
}

const measuredByVu = perVuCounts(measured);
const scheduledByVu = perVuCounts(scheduled);
const completeBlockTotals = { read: 0, create: 0, history: 0 };
let completeBlockN = 0;
let commonCompleteBlocks = Infinity;
const totalMeasured = { read: 0, create: 0, history: 0 };
let totalN = 0;

for (const vu of measuredVus) {
  const role = vuRole.get(vu);
  const pattern = ROLE_PATTERNS[role];
  if (!pattern) {
    fail(`vu ${vu}: unknown role ${role}`);
    continue;
  }
  const actual = measuredByVu.get(vu) || {};
  const n = (actual.read || 0) + (actual.create || 0) + (actual.history || 0);
  const expected = patternHistogram(role, n);
  for (const cat of ['read', 'create', 'history']) {
    if ((actual[cat] || 0) !== expected[cat]) {
      fail(`vu ${vu} (${role}): measured ${cat}=${actual[cat] || 0}, schedule expects ${expected[cat]} for n=${n}`);
    }
  }
  const sched = scheduledByVu.get(vu) || {};
  const schedN = (sched.read || 0) + (sched.create || 0) + (sched.history || 0);
  if (schedN !== n) {
    fail(`vu ${vu}: scheduled iterations ${schedN} != measured intentions ${n} (each iteration must account exactly one intended op)`);
  }
  const completeBlocks = Math.floor(n / PATTERN_LENGTH);
  commonCompleteBlocks = Math.min(commonCompleteBlocks, completeBlocks);
  totalMeasured.read += actual.read || 0;
  totalMeasured.create += actual.create || 0;
  totalMeasured.history += actual.history || 0;
  totalN += n;
}

// Сравниваем одинаковое число полных блоков каждой роли: VU могут иметь разный
// прогресс из-за разной длительности операций, и суммирование разных чисел блоков
// не обязано давать 60/30/10 даже при корректном ролевом расписании.
if (Number.isFinite(commonCompleteBlocks) && commonCompleteBlocks > 0) {
  for (const [role, count] of Object.entries(roleCounts)) {
    const blockHist = patternHistogram(role, commonCompleteBlocks * PATTERN_LENGTH);
    completeBlockTotals.read += blockHist.read * count;
    completeBlockTotals.create += blockHist.create * count;
    completeBlockTotals.history += blockHist.history * count;
  }
  completeBlockN = commonCompleteBlocks * PATTERN_LENGTH * TOTAL_VUS;
}
if (completeBlockN > 0) {
  const r = completeBlockTotals.read / completeBlockN;
  const c = completeBlockTotals.create / completeBlockN;
  const h = completeBlockTotals.history / completeBlockN;
  if (Math.abs(r - 0.6) > 1e-9 || Math.abs(c - 0.3) > 1e-9 || Math.abs(h - 0.1) > 1e-9) {
    fail(`complete ${PATTERN_LENGTH}-iteration blocks mix is ${r}/${c}/${h}, expected exactly 0.6/0.3/0.1`);
  }
} else {
  fail(`no complete ${PATTERN_LENGTH}-iteration block in any VU (window too short for schedule verification)`);
}
const shares = totalN
  ? { read: totalMeasured.read / totalN, create: totalMeasured.create / totalN, history: totalMeasured.history / totalN }
  : { read: 0, create: 0, history: 0 };
for (const [cat, target] of [['read', 0.6], ['create', 0.3], ['history', 0.1]]) {
  if (Math.abs(shares[cat] - target) > 0.01) {
    fail(`aggregate measured share ${cat}=${(shares[cat] * 100).toFixed(2)}%, target ${target * 100}% ±1pp`);
  }
}

// --- ролевая легальность -------------------------------------------------------
const illegalCreates = measured.filter((p) => p.tags.category === 'create' && p.tags.role !== 'INITIATOR');
if (illegalCreates.length > 0) fail(`${illegalCreates.length} create requests by non-INITIATOR role`);

// --- ключи идемпотентности -----------------------------------------------------
// Намеренные создания: один measured sample на намерение.
const createPoints = measured.filter((p) => p.tags.category === 'create');
// Попытки: штатные метрики k6 эмитятся на каждую попытку запроса.
const attemptsByKey = new Map();
for (const p of points.http_reqs) {
  if (!inWindow(p) || p.tags.op !== 'create_task' || !p.tags.key) continue;
  if (!attemptsByKey.has(p.tags.key)) attemptsByKey.set(p.tags.key, []);
  attemptsByKey.get(p.tags.key).push(p);
}
const failedAttemptKeys = new Set();
for (const p of points.http_req_failed) {
  if (!inWindow(p) || p.tags.op !== 'create_task' || !p.tags.key) continue;
  if (p.value === 1) failedAttemptKeys.add(p.tags.key + '@' + p.tags.attempt);
}
const invalidKeys = [];
const retriedKeys = [];
for (const [key, samples] of attemptsByKey) {
  const drafts = new Set(samples.map((p) => p.tags.draft));
  const hashes = new Set(samples.map((p) => p.tags.title_hash));
  if (drafts.size !== 1 || hashes.size !== 1) invalidKeys.push(key);
  const attempts = samples.map((p) => Number(p.tags.attempt)).sort((a, b) => a - b);
  if (attempts.some((a, i) => a !== i + 1)) invalidKeys.push(key);
  if (attempts.length > 1) {
    retriedKeys.push(key);
    // Повтор ключа допустим только после сетевой ошибки: у ключа должен быть
    // ошибочный sample по попытке до итоговой.
    const hasFailedEarlier = attempts.slice(0, -1).some((a) => failedAttemptKeys.has(key + '@' + a));
    if (!hasFailedEarlier) invalidKeys.push(key);
  }
}
if (invalidKeys.length > 0) fail(`${invalidKeys.length} idempotency key(s) reused with changed body or without prior failed attempt`);
const initiatorCreates = createPoints.length;
if (attemptsByKey.size !== initiatorCreates) {
  fail(`distinct Idempotency-Keys=${attemptsByKey.size}, intended creates=${initiatorCreates}`);
}
const keyShape = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;
const badKeyShape = [...attemptsByKey.keys()].filter((k) => !keyShape.test(k));
if (badKeyShape.length > 0) fail(`${badKeyShape.length} Idempotency-Key(s) are not UUIDv4`);

// --- доля ошибок API -----------------------------------------------------------
const errorRate = measured.length ? errors.length / measured.length : 1;
const errorRateThreshold = 0.01;
if (!(errorRate < errorRateThreshold)) fail(`API error rate ${(errorRate * 100).toFixed(3)}% >= ${errorRateThreshold * 100}%`);
const summaryRate = summary?.metrics?.['p18_api_error_rate']?.values?.rate;
if (typeof summaryRate === 'number' && Math.abs(summaryRate - errorRate) > 1e-9) {
  note(`recomputed error rate ${errorRate} differs from k6 summary rate ${summaryRate} (estimator boundaries)`);
}

// --- p95 из raw samples --------------------------------------------------------
function p95(values) {
  if (values.length === 0) return null;
  const sorted = [...values].sort((a, b) => a - b);
  return sorted[Math.min(sorted.length - 1, Math.ceil(0.95 * sorted.length) - 1)];
}
const durations = {
  read: points.p18_read_duration.filter(inWindow).map((p) => p.value),
  create: points.p18_create_duration.filter(inWindow).map((p) => p.value),
  history: points.p18_history_report_duration.filter(inWindow).map((p) => p.value),
};
const thresholds = config?.profile?.thresholds || { readP95Ms: 500, createP95Ms: 1000, historyP95Ms: 500 };
const p95Computed = {
  read: p95(durations.read),
  create: p95(durations.create),
  history_report: p95(durations.history),
};
if (mode === 'p18' || thresholds.enforce === true) {
  if (p95Computed.read === null || p95Computed.read > thresholds.readP95Ms) fail(`p95 read ${p95Computed.read} ms > ${thresholds.readP95Ms} ms`);
  if (p95Computed.create === null || p95Computed.create > thresholds.createP95Ms) fail(`p95 create ${p95Computed.create} ms > ${thresholds.createP95Ms} ms`);
  if (p95Computed.history_report === null || p95Computed.history_report > thresholds.historyP95Ms) fail(`p95 history/report ${p95Computed.history_report} ms > ${thresholds.historyP95Ms} ms`);
}

// --- измерительное окно ----------------------------------------------------------
let windowSpanSec = null;
if (measured.length > 0) {
  const times = measured.map((p) => p.time);
  windowSpanSec = (Math.max(...times) - Math.min(...times)) / 1000;
  if (mode === 'p18') {
    if (expectedMeasure !== '15m') fail(`run-config measureDuration=${expectedMeasure}, expected 15m for mode=p18`);
    if (windowSpanSec < 14 * 60) fail(`measured request span ${(windowSpanSec / 60).toFixed(1)} min < 14 min (15-minute window not covered)`);
    if (windowSpanSec > 16 * 60) fail(`measured request span ${(windowSpanSec / 60).toFixed(1)} min > 16 min (unexpected)`);
  }
}

// --- подтверждённые создания (lost=0 — постобработка WP-07-07) ---------------------
const confirmedCreates = points.p18_confirmed_creates.filter(inWindow).reduce((acc, p) => acc + p.value, 0);
const failedCreates = errors.filter((p) => p.tags.category === 'create').length;
if (confirmedCreates !== initiatorCreates - failedCreates) {
  fail(`confirmed creates ${confirmedCreates} != intended creates ${initiatorCreates} - failed ${failedCreates}`);
}
const distinctVu = measuredVus.length;

// --- environment manifest ---------------------------------------------------------
let manifestResult = null;
if (manifest) {
  manifestResult = validateManifest(manifest);
  for (const w of manifestResult.warnings) note(`manifest WARN: ${w}`);
  for (const e of manifestResult.errors) fail(`manifest: ${e}`);
  if (manifest.dataset && typeof manifest.dataset.sourceTaskCount === 'number' && manifest.dataset.sourceTaskCount !== 5000 && mode === 'p18') {
    fail(`dataset sourceTaskCount=${manifest.dataset.sourceTaskCount}, expected 5000`);
  }
  if (mode === 'p18' && manifest.network && manifest.network.externalAccess && manifest.network.externalAccess.result !== 'blocked') {
    fail(`external access result=${manifest.network.externalAccess.result}, expected blocked (internal network)`);
  }
}

// --- verdict ------------------------------------------------------------------------
const verdict = {
  runDir: runDir,
  mode: mode,
  k6ExitCode: k6ExitCode,
  measuredRequests: measured.length,
  measuredErrors: errors.length,
  apiErrorRate: errorRate,
  roleDistribution: { totalVu: distinctVu, ...roleCounts },
  measuredTotals: { ...totalMeasured, n: totalN },
  measuredShares: shares,
  completeBlockMix: completeBlockN > 0
    ? {
        n: completeBlockN,
        read: completeBlockTotals.read / completeBlockN,
        create: completeBlockTotals.create / completeBlockN,
        history: completeBlockTotals.history / completeBlockN,
      }
    : null,
  distinctIdempotencyKeys: attemptsByKey.size,
  retriedKeys: retriedKeys.length,
  confirmedCreates: confirmedCreates,
  p95Ms: p95Computed,
  thresholds: thresholds,
  windowSpanSec: windowSpanSec,
  timeBounds: timeBounds,
  environmentManifest: manifest
    ? { referenceEquivalent: manifest.referenceEquivalent, differences: manifest.differencesFromReference }
    : null,
  notes: notes,
  failures: failures,
  passed: failures.length === 0,
};
writeFileSync(resolve(runDir, 'verdict.json'), JSON.stringify(verdict, null, 2) + '\n');

console.log(`measured requests: ${measured.length}, errors: ${errors.length} (${(errorRate * 100).toFixed(3)}%)`);
console.log(`roles: ${distinctVu} VU = ${roleCounts.INITIATOR}/${roleCounts.OPERATOR}/${roleCounts.MANAGER} (expected 14/4/2)`);
console.log(`measured shares: read=${(shares.read * 100).toFixed(2)}% create=${(shares.create * 100).toFixed(2)}% history=${(shares.history * 100).toFixed(2)}%`);
if (verdict.completeBlockMix) {
  console.log(`complete ${PATTERN_LENGTH}-block mix: ${(verdict.completeBlockMix.read * 100).toFixed(2)}/${(verdict.completeBlockMix.create * 100).toFixed(2)}/${(verdict.completeBlockMix.history * 100).toFixed(2)} (exact 60/30/10 required)`);
}
console.log(`idempotency keys: ${attemptsByKey.size} distinct, ${retriedKeys.length} retried after network error`);
console.log(`p95 ms: read=${p95Computed.read} create=${p95Computed.create} history/report=${p95Computed.history_report}`);
console.log(`confirmed creates: ${confirmedCreates} (lost=0 проверяется постобработкой WP-07-07, не здесь)`);
if (windowSpanSec !== null) console.log(`measured span: ${(windowSpanSec / 60).toFixed(2)} min`);
for (const n of notes) console.log(`note: ${n}`);
if (failures.length > 0) {
  for (const f of failures) console.log(`FAIL: ${f}`);
  console.log(`VERDICT: FAILED (${failures.length}), see verdict.json`);
  process.exit(1);
}
console.log('VERDICT: PASSED');
