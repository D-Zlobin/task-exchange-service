// WP-00-11: негативные тесты validator'а.
// Каждый кейс вносит ровно один дефект в копию реального контракта/модели
// и требует, чтобы проверки его обнаружили. Контракты в docs/contracts/
// не изменяются: мутации применяются к временным копиям.

import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import YAML from 'yaml';
import { runChecks, DEFAULT_INPUTS } from '../src/check.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const PKG_DIR = resolve(HERE, '..');
const MAIN_API = DEFAULT_INPUTS.mainApi;
const EMULATOR_API = DEFAULT_INPUTS.emulatorApi;
const MAIN_DB = DEFAULT_INPUTS.mainDb;
const EMULATOR_DB = DEFAULT_INPUTS.emulatorDb;

let workDir;
const tempFiles = [];

function tempPath(name) {
  const p = join(workDir, name);
  tempFiles.push(p);
  return p;
}

function mutateYaml(source, mutator, name) {
  const js = YAML.parse(readFileSync(source, 'utf8'));
  mutator(js);
  const target = tempPath(name);
  writeFileSync(target, YAML.stringify(js));
  return target;
}

function mutateText(source, mutator, name) {
  const text = readFileSync(source, 'utf8');
  const target = tempPath(name);
  writeFileSync(target, mutator(text));
  return target;
}

function findingsFor(inputs) {
  return runChecks(inputs).findings;
}

function hasFinding(findings, check, textPart) {
  return findings.some((f) => f.check === check && f.message.includes(textPart));
}

test.before(() => {
  workDir = mkdtempSync(join(tmpdir(), 'secreate-contracts-'));
});

test.after(() => {
  rmSync(workDir, { recursive: true, force: true });
});

// --- Полнота покрытия путей спецификации ---

test('ловит пропущенный путь спецификации (main)', () => {
  const mutated = mutateYaml(MAIN_API, (js) => {
    delete js.paths['/api/dashboard'];
  }, 'main-missing-path.yaml');
  const f = findingsFor({ ...DEFAULT_INPUTS, mainApi: mutated });
  assert.ok(hasFinding(f, 'M-COV-PATHS', 'пропущен путь спецификации: GET /api/dashboard'));
  assert.ok(hasFinding(f, 'M-COV-XREF', 'x-spec-coverage'));
});

test('ловит пропущенный путь спецификации (emulator)', () => {
  const mutated = mutateYaml(EMULATOR_API, (js) => {
    delete js.paths['/management/api/audit'];
  }, 'emu-missing-path.yaml');
  const f = findingsFor({ ...DEFAULT_INPUTS, emulatorApi: mutated });
  assert.ok(hasFinding(f, 'E-COV-PATHS', 'пропущен путь спецификации: GET /management/api/audit'));
});

test('ловит операцию вне спецификации', () => {
  const mutated = mutateYaml(MAIN_API, (js) => {
    js.paths['/api/admin/panel'] = { get: structuredClone(js.paths['/api/me'].get) };
  }, 'main-extra-path.yaml');
  const f = findingsFor({ ...DEFAULT_INPUTS, mainApi: mutated });
  assert.ok(hasFinding(f, 'M-COV-PATHS', 'операция вне спецификации: GET /api/admin/panel'));
});

test('ловит рассинхрон x-spec-coverage и operationId', () => {
  const mutated = mutateYaml(MAIN_API, (js) => {
    js['x-spec-coverage'].find((i) => i.path === '/api/dashboard').operationId = 'wrongId';
  }, 'main-cov-xref.yaml');
  const f = findingsFor({ ...DEFAULT_INPUTS, mainApi: mutated });
  assert.ok(hasFinding(f, 'M-COV-XREF', '/api/dashboard'));
});

// --- Read-only контуры ---

test('ловит изменяющую операцию под /api/external-service/', () => {
  const mutated = mutateYaml(MAIN_API, (js) => {
    const get = structuredClone(js.paths['/api/external-service/tasks'].get);
    get.operationId = 'restartExternalTask';
    js.paths['/api/external-service/tasks'].post = get;
  }, 'main-extsvc-post.yaml');
  const f = findingsFor({ ...DEFAULT_INPUTS, mainApi: mutated });
  assert.ok(hasFinding(f, 'M-EXTSVC-READONLY', 'POST /api/external-service/tasks'));
});

test('ловит изменяющую операцию под /external-api/ (кроме POST /tasks)', () => {
  const mutated = mutateYaml(EMULATOR_API, (js) => {
    const get = structuredClone(js.paths['/external-api/tasks/{businessTaskId}'].get);
    get.operationId = 'externalDeleteTask';
    js.paths['/external-api/tasks/{businessTaskId}'].delete = get;
  }, 'emu-extapi-delete.yaml');
  const f = findingsFor({ ...DEFAULT_INPUTS, emulatorApi: mutated });
  assert.ok(hasFinding(f, 'E-EXTAPI-READONLY', 'DELETE /external-api/tasks/{businessTaskId}'));
});

test('ловит изменяющую операцию журнала консоли владельца', () => {
  const mutated = mutateYaml(EMULATOR_API, (js) => {
    const get = structuredClone(js.paths['/management/api/executions'].get);
    get.operationId = 'managementPurgeExecutions';
    js.paths['/management/api/executions'].post = get;
  }, 'emu-journal-post.yaml');
  const f = findingsFor({ ...DEFAULT_INPUTS, emulatorApi: mutated });
  assert.ok(hasFinding(f, 'E-MGMT-JOURNAL-READONLY', 'POST /management/api/executions'));
});

test('ловит изменяющую операцию руководителя', () => {
  const mutated = mutateYaml(MAIN_API, (js) => {
    const get = structuredClone(js.paths['/api/dashboard'].get);
    get.operationId = 'managerReassign';
    js.paths['/api/dashboard'].post = get;
  }, 'main-manager-post.yaml');
  const f = findingsFor({ ...DEFAULT_INPUTS, mainApi: mutated });
  assert.ok(hasFinding(f, 'M-MANAGER-READONLY', 'POST /api/dashboard'));
});

test('ловит неверные роли изменяющей операции', () => {
  const mutated = mutateYaml(MAIN_API, (js) => {
    js.paths['/api/tasks'].post['x-allowed-roles'] = ['INITIATOR', 'OPERATOR'];
  }, 'main-role-map.yaml');
  const f = findingsFor({ ...DEFAULT_INPUTS, mainApi: mutated });
  assert.ok(hasFinding(f, 'M-ROLE-MAP', 'POST /api/tasks'));
});

// --- Idempotency-Key ---

test('ловит потерянный Idempotency-Key на создании задания', () => {
  const mutated = mutateYaml(MAIN_API, (js) => {
    const op = js.paths['/api/tasks'].post;
    op.parameters = op.parameters.filter((p) => !String(p.$ref).includes('IdempotencyKeyParam'));
  }, 'main-idem-missing.yaml');
  const f = findingsFor({ ...DEFAULT_INPUTS, mainApi: mutated });
  assert.ok(hasFinding(f, 'M-IDEM-REQUIRED', 'POST /api/tasks'));
});

test('ловит потерянный Idempotency-Key на ручной доставке результатов', () => {
  const mutated = mutateYaml(EMULATOR_API, (js) => {
    const op = js.paths['/management/api/results/release'].post;
    op.parameters = op.parameters.filter((p) => !String(p.$ref).includes('IdempotencyKey'));
  }, 'emu-idem-missing.yaml');
  const f = findingsFor({ ...DEFAULT_INPUTS, emulatorApi: mutated });
  assert.ok(hasFinding(f, 'E-IDEM-REQUIRED', 'POST /management/api/results/release'));
});

test('ловит Idempotency-Key там, где он запрещён (запуск сверки)', () => {
  const mutated = mutateYaml(MAIN_API, (js) => {
    js.paths['/api/operator/reconciliation/run'].post.parameters = [
      { $ref: '#/components/parameters/IdempotencyKeyParam' },
    ];
  }, 'main-idem-forbidden.yaml');
  const f = findingsFor({ ...DEFAULT_INPUTS, mainApi: mutated });
  assert.ok(hasFinding(f, 'M-IDEM-FORBIDDEN', 'POST /api/operator/reconciliation/run'));
});

test('ловит Idempotency-Key там, где он запрещён (смена пресета)', () => {
  const mutated = mutateYaml(EMULATOR_API, (js) => {
    js.paths['/management/api/scenario'].put.parameters = [{ $ref: '#/components/parameters/IdempotencyKey' }];
  }, 'emu-idem-forbidden.yaml');
  const f = findingsFor({ ...DEFAULT_INPUTS, emulatorApi: mutated });
  assert.ok(hasFinding(f, 'E-IDEM-FORBIDDEN', 'PUT /management/api/scenario'));
});

// --- Пресеты и идентификаторы ---

test('ловит изменение набора пресетов (main)', () => {
  const mutated = mutateYaml(MAIN_API, (js) => {
    js.components.schemas.ScenarioPreset.enum = ['NORMAL', 'UNAVAILABLE'];
  }, 'main-presets.yaml');
  const f = findingsFor({ ...DEFAULT_INPUTS, mainApi: mutated });
  assert.ok(hasFinding(f, 'M-PRESETS', 'пресеты отличаются от доменного контракта'));
});

test('ловит изменение набора пресетов (emulator)', () => {
  const mutated = mutateYaml(EMULATOR_API, (js) => {
    js.components.schemas.ScenarioPreset.enum = js.components.schemas.ScenarioPreset.enum.filter(
      (p) => p !== 'DELAYED_RESULT_10S',
    );
  }, 'emu-presets.yaml');
  const f = findingsFor({ ...DEFAULT_INPUTS, emulatorApi: mutated });
  assert.ok(hasFinding(f, 'E-PRESETS', 'пресеты отличаются от доменного контракта'));
});

test('ловит неверный формат идентификатора (не uuid)', () => {
  const mutated = mutateYaml(MAIN_API, (js) => {
    js.components.schemas.TaskCreateRequest.properties.draftId = { type: 'string' };
  }, 'main-uuid.yaml');
  const f = findingsFor({ ...DEFAULT_INPUTS, mainApi: mutated });
  assert.ok(hasFinding(f, 'M-UUID', 'draftId'));
});

// --- Сквозная согласованность ---

test('ловит расхождение callback и схемы сверки результата', () => {
  const mutated = mutateYaml(MAIN_API, (js) => {
    js.components.schemas.IntegrationResultMessage.required = ['resultId', 'businessTaskId'];
  }, 'main-cb-divergence.yaml');
  const f = findingsFor({ ...DEFAULT_INPUTS, mainApi: mutated });
  assert.ok(hasFinding(f, 'X-CB-SCHEMA', 'IntegrationResultMessage'));
});

test('ловит расхождение read-only проекции и внешней схемы', () => {
  const mutated = mutateYaml(MAIN_API, (js) => {
    delete js.paths['/api/external-service/state'].get['x-external-path'];
  }, 'main-proj-meta.yaml');
  const f = findingsFor({ ...DEFAULT_INPUTS, mainApi: mutated });
  assert.ok(hasFinding(f, 'X-PROJECTIONS', 'x-external-path'));
});

test('ловит отличие схемы ответа проекции от внешнего контракта', () => {
  const mutated = mutateYaml(MAIN_API, (js) => {
    js.components.schemas.ExternalServiceState.required = js.components.schemas.ExternalServiceState.required.filter(
      (r) => r !== 'tasksReceived',
    );
  }, 'main-proj-schema.yaml');
  const f = findingsFor({ ...DEFAULT_INPUTS, mainApi: mutated });
  assert.ok(hasFinding(f, 'X-PROJECTIONS', '/api/external-service/state'));
});

test('ловит расхождение общих перечислений контрактов', () => {
  const mutated = mutateYaml(MAIN_API, (js) => {
    js.components.schemas.OperationOutcome.enum.push('UNKNOWN');
  }, 'main-shared-enum.yaml');
  const f = findingsFor({ ...DEFAULT_INPUTS, mainApi: mutated });
  assert.ok(hasFinding(f, 'X-ENUMS', 'OperationOutcome'));
});

// --- API ↔ модели БД ---

test('ловит противоречие состояний API и БД (состояние обмена)', () => {
  const mutated = mutateYaml(MAIN_API, (js) => {
    js.components.schemas.ExchangeState.enum = ['PENDING_SEND', 'BRAND_NEW_STATE'];
  }, 'main-db-state.yaml');
  const f = findingsFor({ ...DEFAULT_INPUTS, mainApi: mutated });
  assert.ok(hasFinding(f, 'DB-STATES', 'состояние обмена'));
});

test('ловит противоречие состояний API и БД (мутация модели БД)', () => {
  const mutatedDb = mutateText(MAIN_DB, (text) =>
    text.replace(
      '| `status` | enum | да | `RUNNING`, `COMPLETED`, `FAILED` |',
      '| `status` | enum | да | `RUNNING`, `DONE`, `FAILED` |',
    ),
  'main-db-status.md');
  const f = findingsFor({ ...DEFAULT_INPUTS, mainDb: mutatedDb });
  assert.ok(hasFinding(f, 'DB-STATES', 'reconciliation_runs.status'));
});

test('ловит потерю uuid у идентификатора в модели БД', () => {
  const mutatedDb = mutateText(MAIN_DB, (text) =>
    text
      .replace('| `business_task_id` | uuid | да | Первичный ключ', '| `business_task_id` | bigint | да | Первичный ключ')
      .replace('| `operation_id` | uuid | да | Первичный ключ', '| `operation_id` | bigint | да | Первичный ключ')
      .replace('| `result_id` | uuid | да | Внешний идентификатор', '| `result_id` | bigint | да | Внешний идентификатор'),
  'main-db-ids.md');
  const f = findingsFor({ ...DEFAULT_INPUTS, mainDb: mutatedDb });
  assert.ok(hasFinding(f, 'DB-IDENTIFIERS', 'business_task_id'));
  assert.ok(hasFinding(f, 'DB-IDENTIFIERS', 'operation_id'));
  assert.ok(hasFinding(f, 'DB-IDENTIFIERS', 'result_id'));
});

test('ловит ослабленное ограничение длины в модели БД', () => {
  const mutatedDb = mutateText(MAIN_DB, (text) =>
    text.replaceAll('CHECK (char_length(description) BETWEEN 1 AND 4000)', 'CHECK (char_length(description) BETWEEN 1 AND 100)'),
  'main-db-length.md');
  const f = findingsFor({ ...DEFAULT_INPUTS, mainDb: mutatedDb });
  assert.ok(hasFinding(f, 'DB-FIELD-LENGTHS', 'main-db.md: description CHECK 1…4000'));
});

// --- Redocly CLI: невалидные схемы и неразрешённые ссылки ---

function lintExpectFailure(file, message) {
  try {
    execFileSync(
      process.execPath,
      [join(PKG_DIR, 'node_modules', '@redocly', 'cli', 'bin', 'cli.js'), 'lint', '--config', join(PKG_DIR, 'redocly.yaml'), file],
      { cwd: PKG_DIR, encoding: 'utf8', stdio: 'pipe' },
    );
  } catch (e) {
    const out = `${e.stdout ?? ''}${e.stderr ?? ''}`;
    assert.match(out, /[1-9]\d* errors?/);
    return;
  }
  assert.fail(`Redocly lint должен упасть: ${message}`);
}

test('Redocly ловит неразрешённую ссылку в реальном контракте', () => {
  const mutated = mutateYaml(MAIN_API, (js) => {
    js.components.schemas.TaskCreateRequest.properties.title = { $ref: '#/components/schemas/MissingSchema' };
  }, 'main-dangling.yaml');
  lintExpectFailure(mutated, 'неразрешённая $ref');
});

test('Redocly ловит невалидную схему в реальном контракте', () => {
  const mutated = mutateYaml(MAIN_API, (js) => {
    js.components.schemas.LoginRequest.type = 42;
  }, 'main-badtype.yaml');
  lintExpectFailure(mutated, 'невалидный type');
});

test('Redocly ловит структурное нарушение в реальном контракте', () => {
  const mutated = mutateYaml(MAIN_API, (js) => {
    js.paths['/api/me'].get.parameters = 'not-an-array';
  }, 'main-badparams.yaml');
  lintExpectFailure(mutated, 'параметры не массив');
});
