// WP-00-11: статические проверки полноты и согласованности контрактов Secreate.
// Источники истины: docs/spec/02-domain-rules.md, 03-users-and-api.md,
// 04-emulator-contract.md, docs/contracts/domain.md, docs/contracts/*-db.md.
// Контракты (docs/contracts/*.openapi.yaml) этот скрипт только читает.

import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, resolve } from 'node:path';
import YAML from 'yaml';

const HERE = dirname(fileURLToPath(import.meta.url));
export const REPO_ROOT = resolve(HERE, '..', '..', '..');

export const DEFAULT_INPUTS = {
  mainApi: resolve(REPO_ROOT, 'docs/contracts/main-api.openapi.yaml'),
  emulatorApi: resolve(REPO_ROOT, 'docs/contracts/emulator-api.openapi.yaml'),
  mainDb: resolve(REPO_ROOT, 'docs/contracts/main-db.md'),
  emulatorDb: resolve(REPO_ROOT, 'docs/contracts/emulator-db.md'),
};

const PRESETS_8 = [
  'NORMAL',
  'UNAVAILABLE',
  'THREE_TEMPORARY_FAILURES',
  'LOST_RESPONSE_AFTER_EXECUTION',
  'PERMANENT_CONTENT_REJECTION',
  'EXECUTION_FAILURE',
  'DELAYED_RESULT_10S',
  'MANUAL_RESULT_DELIVERY',
];

const ROLES = ['INITIATOR', 'OPERATOR', 'MANAGER', 'EXTERNAL_SERVICE'];

// Пути спецификации: docs/spec/03-users-and-api.md (все таблицы API),
// docs/spec/04-emulator-contract.md, матрица доступа domain.md §5.
const MAIN_EXPECTED_OPS = [
  ['post', '/api/auth/login'],
  ['post', '/api/auth/logout'],
  ['get', '/api/me'],
  ['get', '/api/tasks'],
  ['post', '/api/tasks'],
  ['get', '/api/tasks/{id}'],
  ['get', '/api/tasks/{id}/history'],
  ['get', '/api/reports/executions'],
  ['get', '/api/reports/executions.csv'],
  ['get', '/api/operator/tasks'],
  ['get', '/api/operator/tasks/{id}'],
  ['get', '/api/operator/tasks/{id}/operations'],
  ['get', '/api/operator/tasks/{id}/results'],
  ['post', '/api/operator/tasks/{id}/retry'],
  ['post', '/api/operator/tasks/{id}/manual-close'],
  ['post', '/api/operator/reconciliation/run'],
  ['get', '/api/operator/reconciliation/runs'],
  ['get', '/api/operator/inbound-errors'],
  ['get', '/api/operator/inbound-errors/{id}'],
  ['post', '/api/operator/inbound-errors/{id}/reprocess'],
  ['post', '/api/operator/inbound-errors/{id}/resolve'],
  ['get', '/api/external-service/state'],
  ['get', '/api/external-service/tasks'],
  ['get', '/api/external-service/tasks/{businessTaskId}'],
  ['get', '/api/external-service/operations'],
  ['get', '/api/external-service/executions'],
  ['get', '/api/external-service/results'],
  ['get', '/api/external-service/audit'],
  ['get', '/api/dashboard'],
  ['post', '/api/integration/results'],
];

const EMULATOR_EXPECTED_OPS = [
  // docs/spec/04-emulator-contract.md §«Вызовы основного приложения»
  ['post', '/external-api/tasks'],
  ['get', '/external-api/results'],
  ['get', '/external-api/tasks/{businessTaskId}'],
  // docs/spec/03-users-and-api.md §«Владелец внешнего сервиса — API консоли»
  ['post', '/management/api/auth/login'],
  ['post', '/management/api/auth/logout'],
  ['get', '/management/api/me'],
  ['get', '/management/api/state'],
  ['get', '/management/api/tasks'],
  ['get', '/management/api/tasks/{businessTaskId}'],
  ['get', '/management/api/operations'],
  ['get', '/management/api/executions'],
  ['get', '/management/api/results'],
  ['put', '/management/api/scenario'],
  ['post', '/management/api/tasks/{businessTaskId}/results'],
  ['post', '/management/api/results/release'],
  ['get', '/management/api/audit'],
  // Технический read-only контур (решение WP-00-07, зафиксировано README №51)
  ['get', '/external-api/results/journal'],
  ['get', '/external-api/state'],
  ['get', '/external-api/tasks'],
  ['get', '/external-api/operations'],
  ['get', '/external-api/executions'],
  ['get', '/external-api/audit'],
];

// Операции, обязанные принимать Idempotency-Key (domain §4.1–4.3, spec 03/04).
const MAIN_IDEMPOTENCY_REQUIRED = [
  ['post', '/api/tasks'],
  ['post', '/api/operator/tasks/{id}/retry'],
  ['post', '/api/operator/tasks/{id}/manual-close'],
  ['post', '/api/operator/inbound-errors/{id}/reprocess'],
  ['post', '/api/operator/inbound-errors/{id}/resolve'],
];
const EMULATOR_IDEMPOTENCY_REQUIRED = [
  ['post', '/management/api/tasks/{businessTaskId}/results'],
  ['post', '/management/api/results/release'],
];
// Изменяющие операции, где Idempotency-Key спецификацией НЕ требуется (domain §4.4, §5.6).
const MAIN_IDEMPOTENCY_FORBIDDEN = [
  ['post', '/api/auth/login'],
  ['post', '/api/auth/logout'],
  ['post', '/api/operator/reconciliation/run'],
  ['post', '/api/integration/results'],
];
const EMULATOR_IDEMPOTENCY_FORBIDDEN = [
  ['post', '/management/api/auth/login'],
  ['post', '/management/api/auth/logout'],
  ['put', '/management/api/scenario'],
  ['post', '/external-api/tasks'],
];

// Точные роли изменяющих и ключевых операций (матрица domain §5).
const MAIN_ROLE_MAP = [
  ['post', '/api/tasks', ['INITIATOR']],
  ['post', '/api/operator/tasks/{id}/retry', ['OPERATOR']],
  ['post', '/api/operator/tasks/{id}/manual-close', ['OPERATOR']],
  ['post', '/api/operator/reconciliation/run', ['OPERATOR']],
  ['post', '/api/operator/inbound-errors/{id}/reprocess', ['OPERATOR']],
  ['post', '/api/operator/inbound-errors/{id}/resolve', ['OPERATOR']],
  ['post', '/api/auth/login', ['INITIATOR', 'OPERATOR', 'MANAGER']],
  ['post', '/api/auth/logout', ['INITIATOR', 'OPERATOR', 'MANAGER']],
  ['get', '/api/me', ['INITIATOR', 'OPERATOR', 'MANAGER']],
  ['get', '/api/dashboard', ['MANAGER']],
  ['post', '/api/integration/results', ['EXTERNAL_SERVICE']],
  ['get', '/api/tasks', ['INITIATOR', 'MANAGER']],
  ['get', '/api/tasks/{id}', ['INITIATOR', 'MANAGER']],
  ['get', '/api/tasks/{id}/history', ['INITIATOR', 'MANAGER']],
];

const UUID_NAMES = new Set(['businessTaskId', 'operationId', 'resultId', 'draftId', 'correlationId']);
const HTTP_METHODS = ['get', 'put', 'post', 'delete', 'patch', 'head', 'options', 'trace'];

// ---------------------------------------------------------------------------
// Загрузка и разбор
// ---------------------------------------------------------------------------

function loadYamlDoc(file) {
  const text = readFileSync(file, 'utf8');
  const doc = YAML.parseDocument(text, { uniqueKeys: false });
  return { doc, js: doc.toJS() };
}

class Finding {
  constructor(check, message, context = '') {
    this.check = check;
    this.message = message;
    this.context = context;
  }
}

function pointerGet(root, pointer) {
  let node = root;
  for (const rawSeg of pointer.split('/').slice(1)) {
    const seg = rawSeg.replace(/~1/g, '/').replace(/~0/g, '~');
    if (node === null || typeof node !== 'object') return undefined;
    node = node[seg];
  }
  return node;
}

function listOperations(api) {
  const ops = [];
  for (const [path, item] of Object.entries(api.paths ?? {})) {
    for (const method of HTTP_METHODS) {
      if (item && typeof item[method] === 'object') {
        ops.push({ path, method, op: item[method] });
      }
    }
  }
  return ops;
}

function resolveSchemaRef(api, node, seen = new Set()) {
  if (node === null || typeof node !== 'object') return node;
  if (typeof node.$ref === 'string') {
    if (seen.has(node.$ref)) return { $recursiveRef: node.$ref };
    const target = node.$ref.startsWith('#/')
      ? pointerGet(api, node.$ref.slice(1))
      : undefined;
    if (target === undefined) return { $unresolvedRef: node.$ref };
    return resolveSchemaRef(api, target, new Set([...seen, node.$ref]));
  }
  return node;
}

// ---------------------------------------------------------------------------
// Проверки OpenAPI
// ---------------------------------------------------------------------------

function checkAllRefsResolve(label, api, findings) {
  const missing = [];
  const visit = (node) => {
    if (node === null || typeof node !== 'object') return;
    if (Array.isArray(node)) return node.forEach(visit);
    for (const [k, v] of Object.entries(node)) {
      if (k === '$ref' && typeof v === 'string' && v.startsWith('#/')) {
        if (pointerGet(api, v.slice(1)) === undefined) missing.push(v);
      } else visit(v);
    }
  };
  visit(api.paths ?? {});
  visit(api.components ?? {});
  if (missing.length) {
    findings.push(new Finding(`${label}-REFS`, `неразрешённые $ref: ${[...new Set(missing)].join(', ')}`));
  }
}

function checkSpecCoverage(label, api, expected, findings) {
  const checkId = `${label}-COV-PATHS`;
  const present = new Set(listOperations(api).map((o) => `${o.method} ${o.path}`));
  for (const [method, path] of expected) {
    if (!present.has(`${method} ${path}`)) {
      findings.push(new Finding(checkId, `пропущен путь спецификации: ${method.toUpperCase()} ${path}`));
    }
  }
  for (const key of present) {
    const [method, path] = key.split(' ');
    if (!expected.some(([m, p]) => m === method && p === path)) {
      findings.push(new Finding(checkId, `операция вне спецификации: ${method.toUpperCase()} ${path}`));
    }
  }
}

function checkCoverageExtension(label, api, findings) {
  const checkId = `${label}-COV-XREF`;
  const coverage = api['x-spec-coverage'];
  const items = Array.isArray(coverage) ? coverage : coverage?.items;
  if (!Array.isArray(items) || items.length === 0) {
    findings.push(new Finding(checkId, 'отсутствует расширение x-spec-coverage'));
    return;
  }
  const seen = new Set();
  const contractOps = new Map(listOperations(api).map((o) => [`${o.method} ${o.path}`, o.op]));
  for (const item of items) {
    const key = `${item.method} ${item.path}`;
    if (seen.has(key)) {
      findings.push(new Finding(checkId, `дубль в x-spec-coverage: ${key}`));
    }
    seen.add(key);
    const op = contractOps.get(key);
    if (!op) {
      findings.push(new Finding(checkId, `x-spec-coverage ссылается на отсутствующую операцию: ${key}`));
    } else if (op.operationId !== item.operationId) {
      findings.push(
        new Finding(checkId, `x-spec-coverage: для ${key} указан operationId ${item.operationId}, в контракте — ${op.operationId}`),
      );
    }
  }
  for (const key of contractOps.keys()) {
    if (!seen.has(key)) {
      findings.push(new Finding(checkId, `операция не покрыта x-spec-coverage: ${key}`));
    }
  }
}

function checkReadOnly(label, api, prefix, allowedMutating, findings, { exact = false } = {}) {
  const checkId = `${label}-READONLY`;
  const matches = (path) =>
    exact ? path === prefix : prefix.endsWith('/') ? path.startsWith(prefix) : path === prefix || path.startsWith(`${prefix}/`);
  for (const { path, method, op } of listOperations(api)) {
    if (!matches(path)) continue;
    if (method === 'get') continue;
    if (allowedMutating.some(([m, p]) => m === method && p === path)) continue;
    findings.push(
      new Finding(checkId, `изменяющая операция под read-only префиксом ${prefix}: ${method.toUpperCase()} ${path} (${op.operationId})`),
    );
  }
}

function checkRoles(api, findings) {
  for (const { path, method, op } of listOperations(api)) {
    const where = `${method.toUpperCase()} ${path}`;
    const roles = op['x-allowed-roles'];
    if (!Array.isArray(roles) || roles.length === 0) {
      findings.push(new Finding('M-ROLES', `операция без x-allowed-roles: ${where}`));
      continue;
    }
    for (const role of roles) {
      if (!ROLES.includes(role)) {
        findings.push(new Finding('M-ROLES', `неизвестная роль ${role}: ${where}`));
      }
    }
    if (roles.includes('MANAGER') && method !== 'get' && !(method === 'post' && (path === '/api/auth/logout' || path === '/api/auth/login'))) {
      findings.push(
        new Finding('M-MANAGER-READONLY', `руководитель не имеет изменяющих операций (кроме входа/выхода): ${where}`),
      );
    }
  }
  for (const [method, path, expected] of MAIN_ROLE_MAP) {
    const op = api.paths?.[path]?.[method];
    if (!op) continue; // отсутствие пути ловится покрытием
    const actual = op['x-allowed-roles'] ?? [];
    if (JSON.stringify([...actual].sort()) !== JSON.stringify([...expected].sort())) {
      findings.push(
        new Finding('M-ROLE-MAP', `роли ${method.toUpperCase()} ${path}: ожидаются [${expected}], фактически [${actual}]`),
      );
    }
  }
}

function idempotencyParams(api, op) {
  return (op.parameters ?? [])
    .map((p) => (typeof p.$ref === 'string' ? resolveSchemaRef(api, p) : p))
    .filter((p) => p && p.in === 'header' && p.name === 'Idempotency-Key');
}

function checkIdempotency(label, api, requiredList, forbiddenList, findings) {
  for (const [method, path] of requiredList) {
    const op = api.paths?.[path]?.[method];
    if (!op) continue;
    const params = idempotencyParams(api, op);
    if (params.length === 0) {
      findings.push(new Finding(`${label}-IDEM-REQUIRED`, `отсутствует обязательный Idempotency-Key: ${method.toUpperCase()} ${path}`));
      continue;
    }
    for (const p of params) {
      const s = resolveSchemaRef(api, p.schema ?? {});
      if (p.required !== true || s.type !== 'string' || s.minLength !== 1 || s.maxLength !== 255) {
        findings.push(
          new Finding(`${label}-IDEM-REQUIRED`, `Idempotency-Key должен быть required string 1…255: ${method.toUpperCase()} ${path}`),
        );
      }
    }
  }
  for (const { path, method, op } of listOperations(api)) {
    if (method === 'get') continue;
    const forbidden = forbiddenList.some(([m, p]) => m === method && p === path);
    const required = requiredList.some(([m, p]) => m === method && p === path);
    if (forbidden && idempotencyParams(api, op).length > 0) {
      findings.push(
        new Finding(`${label}-IDEM-FORBIDDEN`, `Idempotency-Key не требуется спецификацией: ${method.toUpperCase()} ${path} (${op.operationId})`),
      );
    }
    if (!forbidden && !required && idempotencyParams(api, op).length > 0) {
      findings.push(
        new Finding(`${label}-IDEM-FORBIDDEN`, `неучтённая изменяющая операция с Idempotency-Key: ${method.toUpperCase()} ${path} (${op.operationId})`),
      );
    }
  }
}

function checkPresets(label, api, findings) {
  const schema = api.components?.schemas?.ScenarioPreset;
  const actual = schema?.enum;
  if (!Array.isArray(actual)) {
    findings.push(new Finding(`${label}-PRESETS`, 'отсутствует схема ScenarioPreset с enum'));
    return;
  }
  const missing = PRESETS_8.filter((p) => !actual.includes(p));
  const extra = actual.filter((p) => !PRESETS_8.includes(p));
  if (missing.length || extra.length) {
    findings.push(
      new Finding(
        `${label}-PRESETS`,
        `пресеты отличаются от доменного контракта (domain §6, spec 04): отсутствуют [${missing}], лишние [${extra}]`,
      ),
    );
  }
}

function checkUuidFormats(label, api, findings) {
  const checkId = `${label}-UUID`;
  const seen = new Set();
  const verify = (name, node, where) => {
    const s = resolveSchemaRef(api, node ?? {});
    const types = Array.isArray(s.type) ? s.type : [s.type];
    if (types.includes('string') && s.format !== 'uuid') {
      const key = `${where}:${name}`;
      if (!seen.has(key)) {
        seen.add(key);
        findings.push(new Finding(checkId, `${name} должен быть string/format uuid: ${where}`));
      }
    }
  };
  const visitProps = (schema, where) => {
    if (schema === null || typeof schema !== 'object') return;
    if (Array.isArray(schema)) return schema.forEach((s) => visitProps(s, where));
    for (const [key, value] of Object.entries(schema)) {
      if (key === 'properties' && value && typeof value === 'object') {
        for (const [propName, propSchema] of Object.entries(value)) {
          if (UUID_NAMES.has(propName)) verify(propName, propSchema, where);
        }
      }
      if (key === 'items' && value && typeof value === 'object' && !Array.isArray(value)) {
        visitProps(value, where);
      }
      if (typeof value === 'object') visitProps(value, where);
    }
  };
  for (const { path, method, op } of listOperations(api)) {
    const where = `${method.toUpperCase()} ${path}`;
    const requestSchema = op.requestBody?.content?.['application/json']?.schema;
    if (requestSchema) visitProps(resolveSchemaRef(api, requestSchema), where);
    for (const response of Object.values(op.responses ?? {})) {
      const r = typeof response.$ref === 'string' ? resolveSchemaRef(api, response) : response;
      for (const media of Object.values(r?.content ?? {})) {
        if (media?.schema) visitProps(resolveSchemaRef(api, media.schema), where);
      }
    }
    for (const param of op.parameters ?? []) {
      const p = typeof param.$ref === 'string' ? resolveSchemaRef(api, param) : param;
      if (UUID_NAMES.has(p?.name)) verify(p.name, p.schema, `${where} (parameter)`);
    }
  }
  for (const [name, schema] of Object.entries(api.components?.schemas ?? {})) {
    visitProps(resolveSchemaRef(api, schema), `schema ${name}`);
  }
}

function checkMainSecurity(api, findings) {
  const schemes = api.components?.securitySchemes ?? {};
  if (schemes.sessionCookie?.in !== 'cookie' || schemes.sessionCookie?.name !== 'SECREATE_SESSION') {
    findings.push(new Finding('M-SECURITY', 'схема sessionCookie должна быть apiKey in cookie SECREATE_SESSION'));
  }
  if (schemes.serviceToken?.in !== 'header' || schemes.serviceToken?.name !== 'X-Service-Token') {
    findings.push(new Finding('M-SECURITY', 'схема serviceToken должна быть apiKey in header X-Service-Token'));
  }
  const cb = api.paths?.['/api/integration/results']?.post;
  if (JSON.stringify(cb?.security) !== JSON.stringify([{ serviceToken: [] }])) {
    findings.push(new Finding('M-SECURITY', 'callback POST /api/integration/results должен требовать serviceToken'));
  }
  const login = api.paths?.['/api/auth/login']?.post;
  if (JSON.stringify(login?.security) !== JSON.stringify([])) {
    findings.push(new Finding('M-SECURITY', 'POST /api/auth/login должен иметь security: [] (вход без сессии)'));
  }
}

function checkEmulatorSecurity(api, findings) {
  const schemes = api.components?.securitySchemes ?? {};
  if (schemes.ServiceAuth?.in !== 'header' || schemes.ServiceAuth?.name !== 'X-Service-Token') {
    findings.push(new Finding('E-SECURITY', 'схема ServiceAuth должна быть apiKey in header X-Service-Token'));
  }
  if (schemes.OwnerSession?.in !== 'cookie' || schemes.OwnerSession?.name !== 'EMULATOR_OWNER_SESSION') {
    findings.push(new Finding('E-SECURITY', 'схема OwnerSession должна быть apiKey in cookie EMULATOR_OWNER_SESSION'));
  }
  for (const { path, method, op } of listOperations(api)) {
    if (path.startsWith('/external-api/')) {
      if (JSON.stringify(op.security) !== JSON.stringify([{ ServiceAuth: [] }])) {
        findings.push(new Finding('E-SECURITY', `/external-api/ требует ServiceAuth: ${method.toUpperCase()} ${path}`));
      }
    } else if (path.startsWith('/management/api/')) {
      const expected = path === '/management/api/auth/login' && method === 'post' ? [] : [{ OwnerSession: [] }];
      if (JSON.stringify(op.security) !== JSON.stringify(expected)) {
        findings.push(new Finding('E-SECURITY', `неверная схема безопасности: ${method.toUpperCase()} ${path}`));
      }
    }
  }
}

// ---------------------------------------------------------------------------
// Канонизация схем для сравнения
// ---------------------------------------------------------------------------

const ANNOTATION_KEYS = new Set(['description', 'summary', 'example', 'examples', 'deprecated', 'x-enum-values', 'title']);

function canonicalize(api, node, seen = new Set()) {
  const resolved = resolveSchemaRef(api, node, seen);
  if (resolved === null || typeof resolved !== 'object') return resolved;
  if (Array.isArray(resolved)) return resolved.map((v) => canonicalize(api, v, seen));
  const out = {};
  for (const key of Object.keys(resolved).sort()) {
    if (ANNOTATION_KEYS.has(key)) continue;
    const value = resolved[key];
    if (key === 'enum' && Array.isArray(value)) {
      out[key] = [...value].sort();
    } else if (key === 'required' && Array.isArray(value)) {
      out[key] = [...value].sort();
    } else if (key === 'type' && Array.isArray(value)) {
      out[key] = [...value].sort();
    } else if (value !== null && typeof value === 'object') {
      out[key] = canonicalize(api, value, seen);
    } else {
      out[key] = value;
    }
  }
  return out;
}

function deepEqual(a, b) {
  return JSON.stringify(a) === JSON.stringify(b);
}

function response200Schema(api, op) {
  const r = resolveSchemaRef(api, op?.responses?.['200'] ?? {});
  return resolveSchemaRef(api, r?.content?.['application/json']?.schema ?? {});
}

function checkCallbackEquivalence(mainApi, emulatorApi, findings) {
  const a = canonicalize(mainApi, mainApi.components?.schemas?.IntegrationResultMessage ?? {});
  const b = canonicalize(emulatorApi, emulatorApi.components?.schemas?.ResultMessage ?? {});
  if (!deepEqual(a, b)) {
    findings.push(
      new Finding('X-CB-SCHEMA', 'IntegrationResultMessage (main-api) и ResultMessage (emulator-api) не идентичны; callback и сверка должны нести одинаковую семантику результата (spec 04 §«Правила контракта»)'),
    );
  }
}

function checkProjections(mainApi, emulatorApi, findings) {
  for (const { path, method, op } of listOperations(mainApi)) {
    if (!path.startsWith('/api/external-service/')) continue;
    const extPath = op['x-external-path'];
    const extOpId = op['x-external-operation-id'];
    const where = `${method.toUpperCase()} ${path}`;
    if (!extPath || !extOpId) {
      findings.push(new Finding('X-PROJECTIONS', `проекция без x-external-path/x-external-operation-id: ${where}`));
      continue;
    }
    const extOp = emulatorApi.paths?.[extPath]?.[method];
    if (!extOp) {
      findings.push(new Finding('X-PROJECTIONS', `внешняя операция не найдена: ${method.toUpperCase()} ${extPath} (для ${where})`));
      continue;
    }
    if (extOp.operationId !== extOpId) {
      findings.push(new Finding('X-PROJECTIONS', `x-external-operation-id ${extOpId} не совпадает с ${extOp.operationId} для ${method.toUpperCase()} ${extPath}`));
    }
    const localParams = new Set((op.parameters ?? []).map((p) => {
      const rp = typeof p.$ref === 'string' ? resolveSchemaRef(mainApi, p) : p;
      return `${rp.in}:${rp.name}`;
    }));
    const extParams = new Set((extOp.parameters ?? []).map((p) => {
      const rp = typeof p.$ref === 'string' ? resolveSchemaRef(emulatorApi, p) : p;
      return `${rp.in}:${rp.name}`;
    }));
    if (!deepEqual([...localParams].sort(), [...extParams].sort())) {
      findings.push(new Finding('X-PROJECTIONS', `параметры проекции отличаются от ${method.toUpperCase()} ${extPath}: [${[...localParams]}] vs [${[...extParams]}]`));
    }
    const localSchema = canonicalize(mainApi, response200Schema(mainApi, op));
    const extSchema = canonicalize(emulatorApi, response200Schema(emulatorApi, extOp));
    if (!deepEqual(localSchema, extSchema)) {
      findings.push(new Finding('X-PROJECTIONS', `схема ответа проекции ${where} не совпадает с ${method.toUpperCase()} ${extPath}`));
    }
  }
}

function checkSharedEnums(mainApi, emulatorApi, findings) {
  const mainSchemas = mainApi.components?.schemas ?? {};
  const emuSchemas = emulatorApi.components?.schemas ?? {};
  for (const name of Object.keys(mainSchemas)) {
    const a = mainSchemas[name]?.enum;
    const b = emuSchemas[name]?.enum;
    if (!Array.isArray(a) || !Array.isArray(b)) continue;
    if (!deepEqual([...a].sort(), [...b].sort())) {
      findings.push(new Finding('X-ENUMS', `общая схема ${name} имеет разные enum в контрактах: [${a}] vs [${b}]`));
    }
  }
}

// ---------------------------------------------------------------------------
// Проверки API ↔ модели БД
// ---------------------------------------------------------------------------

const ALL_CAPS_TOKEN = /`([A-Z][A-Z0-9_]{1,})`/g;

function extractTokens(text, { exclude = [] } = {}) {
  const out = new Set();
  for (const match of text.matchAll(ALL_CAPS_TOKEN)) {
    if (!exclude.includes(match[1])) out.add(match[1]);
  }
  return out;
}

// Строка таблицы с полем `field`; anchor (если задан) должен встречаться
// в той же строке — для однозначного выбора среди одноимённых полей.
function tableRow(md, field, anchor = null) {
  for (const line of md.split('\n')) {
    const trimmed = line.trim();
    if (!trimmed.startsWith('|')) continue;
    if (anchor !== null && !trimmed.includes(anchor)) continue;
    const cells = trimmed.split('|').map((s) => s.trim());
    const idx = cells.findIndex((c) => c === `\`${field}\``);
    if (idx !== -1) return cells.slice(idx + 3).join(' | ');
  }
  return null;
}

// Документ с переносами строк, прижатыми к одной строке (для поиска по шаблону
// независимо от ручного форматирования абзацев).
function normDoc(md) {
  return md.replace(/[ \t]*\n[ \t]*/g, ' ');
}

function patternTokens(norm, re) {
  const m = norm.match(re);
  return m ? extractTokens(m[0]) : null;
}

function rowTokens(md, field, anchor, options) {
  const cell = tableRow(md, field, anchor);
  return cell === null ? null : extractTokens(cell, options);
}

// Пары «схема OpenAPI ↔ поле-enum модели БД» для одного и того же понятия.
// Там, где оба артефакта фиксируют набор состояний, наборы обязаны совпадать.
function dbStatePairs() {
  return [
    {
      api: ['main', 'ExchangeState'],
      db: { file: 'mainDb', row: 'exchange_state' },
      concept: 'состояние обмена (delivery_queue.exchange_state)',
    },
    {
      api: ['main', 'ErrorClass'],
      db: { file: 'mainDb', row: 'last_error_class' },
      concept: 'класс последней ошибки обмена (delivery_queue.last_error_class)',
    },
    {
      api: ['main', 'ResultOutcome'],
      db: { file: 'mainDb', row: 'outcome' },
      concept: 'исход результата (received_results.outcome)',
    },
    {
      api: ['main', 'ResultSource'],
      db: { file: 'mainDb', row: 'result_origin' },
      concept: 'происхождение результата (received_results.result_origin)',
    },
    {
      api: ['main', 'ResultChannel'],
      db: { file: 'mainDb', row: 'source' },
      concept: 'канал получения результата (received_results.source)',
    },
    {
      api: ['main', 'InboundErrorClass'],
      db: { file: 'mainDb', row: 'error_class', anchor: '`MALFORMED_PAYLOAD`' },
      concept: 'класс входящей ошибки (inbound_errors.error_class)',
    },
    {
      api: ['main', 'InboundErrorStatus'],
      db: { file: 'mainDb', row: 'status', anchor: '`OPEN` или `RESOLVED`' },
      concept: 'состояние входящей ошибки (inbound_errors.status)',
    },
    {
      api: ['main', 'ReconciliationStatus'],
      db: { file: 'mainDb', row: 'status', anchor: '`COMPLETED`' },
      concept: 'состояние запуска сверки (reconciliation_runs.status)',
    },
    {
      api: ['main', 'DiscrepancyType'],
      db: { file: 'mainDb', row: 'type', rowAnchor: 'external_seq' },
      concept: 'тип расхождения сверки (reconciliation_findings.type)',
    },
    {
      api: ['main', 'Role'],
      db: { file: 'mainDb', row: 'role' },
      concept: 'роль пользователя (users.role)',
    },
    {
      api: ['emulator', 'ExternalTaskStatus'],
      db: { file: 'emulatorDb', row: 'status' },
      concept: 'внешнее состояние задания (external_task.status)',
    },
    {
      api: ['emulator', 'OperationOutcome'],
      db: { file: 'emulatorDb', row: 'outcome' },
      concept: 'исход входящей операции (incoming_operation.outcome)',
    },
    {
      api: ['emulator', 'ExecutionOutcome'],
      db: { file: 'emulatorDb', row: 'outcome', anchor: 'исход исполнения' },
      concept: 'исход бизнес-исполнения (execution.outcome)',
    },
    {
      api: ['emulator', 'ResultOutcome'],
      db: { file: 'emulatorDb', row: 'outcome', anchor: 'исход сообщения' },
      concept: 'исход результата (result.outcome)',
    },
    {
      api: ['emulator', 'ResultSource'],
      db: { file: 'emulatorDb', row: 'source', rowAnchor: 'origin_operation_id' },
      concept: 'происхождение результата (result.source)',
    },
    {
      api: ['emulator', 'DeliveryStatus'],
      db: { file: 'emulatorDb', row: 'delivery_status' },
      concept: 'состояние доставки результата (result.delivery_status)',
      exclude: PRESETS_8,
    },
    {
      api: ['emulator', 'AuditAction'],
      db: {
        file: 'emulatorDb',
        row: 'action',
        // решение §10.5: четыре значения совпадают с AuditAction [07]
        pattern: /`SCENARIO_CHANGED`\/`CORRECTED_RESULT_CREATED`\/`RESULTS_RELEASED`\/`RESULT_DELIVERED`/,
      },
      concept: 'тип записи внешнего аудита (external_audit.action)',
    },
    {
      api: ['emulator', 'AuditActorKind'],
      db: { file: 'emulatorDb', pattern: /`actor_kind`\s+`USER`\/`SYSTEM`/ },
      concept: 'вид автора внешнего аудита (external_audit.actor_kind)',
    },
    {
      api: ['emulator', 'ScenarioPreset'],
      db: { file: 'emulatorDb', pattern: /Набор пресетов фиксирован ровно восемью значениями.*?`MANUAL_RESULT_DELIVERY`/ },
      concept: 'активный глобальный пресет (scenario_state.active_preset)',
    },
  ];
}

function checkDbStates(apis, dbs, findings) {
  for (const pair of dbStatePairs()) {
    const [which, schemaName] = pair.api;
    const apiEnum = apis[which]?.components?.schemas?.[schemaName]?.enum;
    const dbText = dbs[pair.db.file];
    let dbSet;
    if (pair.db.pattern) {
      dbSet = patternTokens(normDoc(dbText), pair.db.pattern) ?? new Set();
      if (pair.db.row) {
        const row = rowTokens(dbText, pair.db.row, pair.db.anchor ?? null, { exclude: pair.exclude });
        if (row) for (const t of row) dbSet.add(t);
      }
    } else {
      dbSet = rowTokens(dbText, pair.db.row, pair.db.anchor ?? null, { exclude: pair.exclude });
    }
    if (!Array.isArray(apiEnum) || dbSet === null || dbSet.size === 0) {
      findings.push(new Finding('DB-STATES', `не удалось извлечь vocabulary для ${pair.concept}`));
      continue;
    }
    const apiSet = new Set(apiEnum);
    const missing = [...apiSet].filter((v) => !dbSet.has(v));
    const extra = [...dbSet].filter((v) => !apiSet.has(v));
    if (missing.length || extra.length) {
      findings.push(
        new Finding(
          'DB-STATES',
          `противоречие API и модели БД по состояниям «${pair.concept}»: в API [${[...apiSet]}], в БД [${[...dbSet].sort()}]`,
        ),
      );
    }
  }
}

function checkDbIdentifiers(dbs, findings) {
  for (const [fileKey, label] of [['mainDb', 'main-db.md'], ['emulatorDb', 'emulator-db.md']]) {
    const text = dbs[fileKey];
    for (const id of ['business_task_id', 'operation_id', 'result_id']) {
      const rowRe = new RegExp('^\\|\\s*`' + id + '`\\s*\\|\\s*([^|]+)\\|', 'gm');
      let found = 0;
      for (const match of text.matchAll(rowRe)) {
        found += 1;
        if (!/uuid/.test(match[1])) {
          findings.push(
            new Finding('DB-IDENTIFIERS', `${label}: ${id} объявлен типом «${match[1].trim()}», ожидается uuid (domain §9, решение 2)`),
          );
        }
      }
      if (found === 0) {
        findings.push(new Finding('DB-IDENTIFIERS', `${label}: поле ${id} не найдено в сущностях`));
      }
    }
  }
}

function checkFieldLengths(apis, dbs, findings) {
  const expect = (schema, name, min, max, label, findings2) => {
    const p = schema?.properties?.[name];
    if (!p || p.minLength !== min || p.maxLength !== max) {
      findings2.push(new Finding('DB-FIELD-LENGTHS', `${label}: ${name} должен иметь minLength ${min}, maxLength ${max}`));
    }
  };
  expect(apis.main.components?.schemas?.TaskCreateRequest, 'title', 1, 255, 'main-api TaskCreateRequest', findings);
  expect(apis.main.components?.schemas?.TaskCreateRequest, 'description', 1, 4000, 'main-api TaskCreateRequest', findings);
  expect(apis.emulator.components?.schemas?.SubmitExternalTaskRequest, 'title', 1, 255, 'emulator-api SubmitExternalTaskRequest', findings);
  expect(apis.emulator.components?.schemas?.SubmitExternalTaskRequest, 'description', 1, 4000, 'emulator-api SubmitExternalTaskRequest', findings);
  const patterns = [
    [dbs.mainDb, /char_length\(title\) BETWEEN 1 AND 255/, 'main-db.md: title CHECK 1…255'],
    [dbs.mainDb, /char_length\(description\) BETWEEN 1 AND 4000/, 'main-db.md: description CHECK 1…4000'],
    [dbs.emulatorDb, /char_length\(title\) BETWEEN 1 AND 255/, 'emulator-db.md: title CHECK 1…255'],
    [dbs.emulatorDb, /char_length\(description\) BETWEEN 1 AND 4000/, 'emulator-db.md: description CHECK 1…4000'],
  ];
  for (const [text, re, label] of patterns) {
    if (!re.test(text)) {
      findings.push(new Finding('DB-FIELD-LENGTHS', `отсутствует ограничение: ${label}`));
    }
  }
}

// ---------------------------------------------------------------------------
// Сборка
// ---------------------------------------------------------------------------

export function runChecks(inputs = DEFAULT_INPUTS) {
  const findings = [];
  const errors = [];

  let mainApi, emulatorApi;
  try {
    mainApi = loadYamlDoc(inputs.mainApi).js;
  } catch (e) {
    errors.push(`main-api не разобран: ${e.message}`);
  }
  try {
    emulatorApi = loadYamlDoc(inputs.emulatorApi).js;
  } catch (e) {
    errors.push(`emulator-api не разобран: ${e.message}`);
  }
  const dbs = {
    mainDb: readFileSync(inputs.mainDb, 'utf8'),
    emulatorDb: readFileSync(inputs.emulatorDb, 'utf8'),
  };
  if (errors.length) {
    return { findings: errors.map((m) => new Finding('LOAD', m)), errors };
  }

  checkAllRefsResolve('M', mainApi, findings);
  checkAllRefsResolve('E', emulatorApi, findings);

  checkSpecCoverage('M', mainApi, MAIN_EXPECTED_OPS, findings);
  checkCoverageExtension('M', mainApi, findings);
  checkReadOnly('M-EXTSVC', mainApi, '/api/external-service/', [], findings);
  checkRoles(mainApi, findings);
  checkIdempotency('M', mainApi, MAIN_IDEMPOTENCY_REQUIRED, MAIN_IDEMPOTENCY_FORBIDDEN, findings);
  checkPresets('M', mainApi, findings);
  checkUuidFormats('M', mainApi, findings);
  checkMainSecurity(mainApi, findings);

  checkSpecCoverage('E', emulatorApi, EMULATOR_EXPECTED_OPS, findings);
  checkCoverageExtension('E', emulatorApi, findings);
  checkReadOnly('E-EXTAPI', emulatorApi, '/external-api/', [['post', '/external-api/tasks']], findings);
  for (const p of ['/management/api/operations', '/management/api/executions', '/management/api/results', '/management/api/audit']) {
    checkReadOnly('E-MGMT-JOURNAL', emulatorApi, p, [], findings, { exact: true });
  }
  checkIdempotency('E', emulatorApi, EMULATOR_IDEMPOTENCY_REQUIRED, EMULATOR_IDEMPOTENCY_FORBIDDEN, findings);
  checkPresets('E', emulatorApi, findings);
  checkUuidFormats('E', emulatorApi, findings);
  checkEmulatorSecurity(emulatorApi, findings);

  checkCallbackEquivalence(mainApi, emulatorApi, findings);
  checkProjections(mainApi, emulatorApi, findings);
  checkSharedEnums(mainApi, emulatorApi, findings);

  checkDbStates({ main: mainApi, emulator: emulatorApi }, dbs, findings);
  checkDbIdentifiers(dbs, findings);
  checkFieldLengths({ main: mainApi, emulator: emulatorApi }, dbs, findings);

  return { findings, errors: [] };
}

// ---------------------------------------------------------------------------
// CLI
// ---------------------------------------------------------------------------

function main() {
  const { findings } = runChecks();
  const checks = [
    'M-REFS', 'E-REFS',
    'M-COV-PATHS', 'M-COV-XREF', 'M-EXTSVC-READONLY', 'M-ROLES', 'M-MANAGER-READONLY', 'M-ROLE-MAP',
    'M-IDEM-REQUIRED', 'M-IDEM-FORBIDDEN', 'M-PRESETS', 'M-UUID', 'M-SECURITY',
    'E-COV-PATHS', 'E-COV-XREF', 'E-EXTAPI-READONLY', 'E-MGMT-JOURNAL-READONLY',
    'E-IDEM-REQUIRED', 'E-IDEM-FORBIDDEN', 'E-PRESETS', 'E-UUID', 'E-SECURITY',
    'X-CB-SCHEMA', 'X-PROJECTIONS', 'X-ENUMS',
    'DB-STATES', 'DB-IDENTIFIERS', 'DB-FIELD-LENGTHS',
  ];
  const byCheck = new Map(checks.map((c) => [c, []]));
  for (const f of findings) {
    if (!byCheck.has(f.check)) byCheck.set(f.check, []);
    byCheck.get(f.check).push(f);
  }
  let failed = 0;
  for (const [check, list] of byCheck) {
    if (list.length === 0) {
      console.log(`PASS  ${check}`);
    } else {
      failed += list.length;
      console.log(`FAIL  ${check} (${list.length})`);
      for (const f of list) console.log(`      - ${f.message}`);
    }
  }
  console.log('');
  if (failed > 0) {
    console.log(`Итог: найдено находок — ${failed}. Контракты не согласованы.`);
    process.exitCode = 1;
  } else {
    console.log('Итог: все статические проверки пройдены.');
  }
}

if (process.argv[1] && fileURLToPath(import.meta.url) === resolve(process.argv[1])) {
  main();
}
