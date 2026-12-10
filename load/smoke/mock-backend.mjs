#!/usr/bin/env node
// Локальный mock основного backend для smoke-проверки k6-профиля П18.
// НЕ является частью измеряемого стека: воспроизводит форматы
// docs/contracts/main-api.openapi.yaml ровно настолько, насколько нужно
// сценарию load/k6/p18-profile.js (логины/cookie, пейджинг, создание с
// Idempotency-Key и draftId, история/отчёты/операторские представления).
// Демонстрационные учётные записи — контрактные (load-initiator-01…14 и т.д.).
import http from 'node:http';
import { randomUUID } from 'node:crypto';

const PORT = Number(process.env.P18_MOCK_PORT || 18080);
const SEEDED_TASKS = 5000;

const ROLE_OF = { initiator: 'INITIATOR', operator: 'OPERATOR', manager: 'MANAGER' };
const sessions = new Map(); // token -> {login, role}
const idem = new Map(); // idempotency key -> {body, task}
const ownedIds = new Map(); // login -> [ids]
const allIds = [];

for (let i = 0; i < SEEDED_TASKS; i++) {
  const id = randomUUID();
  allIds.push(id);
  const owners = [`load-initiator-${String((i % 14) + 1).padStart(2, '0')}`];
  for (const o of owners) {
    if (!ownedIds.has(o)) ownedIds.set(o, []);
    ownedIds.get(o).push(id);
  }
}
const tasks = new Map(); // id -> minimal record

function page(arr, query) {
  const pageNo = Number(query.get('page') || '0');
  const size = Math.min(Number(query.get('size') || '20'), 100);
  const start = pageNo * size;
  const content = arr.slice(start, start + size).map((id) => taskItem(id));
  return { content, page: pageNo, size, totalElements: arr.length, totalPages: Math.ceil(arr.length / size) };
}

function taskItem(id) {
  let t = tasks.get(id);
  if (!t) {
    t = {
      businessTaskId: id,
      title: `Сидированное задание ${id.slice(0, 8)}`,
      description: 'seed',
      createdAt: '2026-12-01T10:00:00Z',
      initiatorLogin: `load-initiator-${String((allIds.indexOf(id) % 14) + 1).padStart(2, '0')}`,
      userStatus: 'DONE',
      exchangeState: 'DELIVERED',
      actualOutcome: 'SUCCESS',
      correctedFromTaskId: null,
    };
    tasks.set(id, t);
  }
  return t;
}

function send(res, status, body, headers) {
  const payload = typeof body === 'string' ? body : JSON.stringify(body);
  res.writeHead(status, Object.assign({ 'Content-Type': 'application/json' }, headers || {}));
  res.end(payload);
}

function sessionOf(req) {
  const cookie = req.headers.cookie || '';
  const m = /SECREATE_SESSION=([^;]+)/.exec(cookie);
  if (!m) return null;
  return sessions.get(m[1]) || null;
}

const server = http.createServer((req, res) => {
  // Небольшая имитация серверной работы, чтобы длительности были ненулевыми.
  const url = new URL(req.url, 'http://mock');
  const path = url.pathname;

  if (path === '/actuator/health') return send(res, 200, { status: 'UP' });

  if (path === '/api/auth/login' && req.method === 'POST') {
    let raw = '';
    req.on('data', (c) => (raw += c));
    return req.on('end', () => {
      let parsed;
      try {
        parsed = JSON.parse(raw);
      } catch (e) {
        return send(res, 400, { status: 400, code: 'VALIDATION', message: 'bad json', path });
      }
      const m = /^load-(initiator|operator|manager)-(\d{2})$/.exec(parsed.login || '');
      const role = m ? ROLE_OF[m[1]] : null;
      const expectedPassword = m ? `load-${m[1]}-password` : null;
      if (!role || parsed.password !== expectedPassword) {
        return send(res, 401, { status: 401, code: 'UNAUTHORIZED', message: 'invalid credentials', path });
      }
      const token = `mock-${randomUUID()}`;
      sessions.set(token, { login: parsed.login, role });
      return send(res, 200, { login: parsed.login, displayName: parsed.login, role }, { 'Set-Cookie': `SECREATE_SESSION=${token}; Path=/; HttpOnly` });
    });
  }

  const sess = sessionOf(req);
  if (!sess) return send(res, 401, { status: 401, code: 'UNAUTHENTICATED', message: 'no session', path });

  if (path === '/api/me') return send(res, 200, { login: sess.login, displayName: sess.login, role: sess.role });

  const taskCard = /^\/api\/tasks\/([0-9a-f-]{36})$/.exec(path);
  const taskHistory = /^\/api\/tasks\/([0-9a-f-]{36})\/history$/.exec(path);

  if (path === '/api/tasks' && req.method === 'GET') {
    const ids = sess.role === 'MANAGER' ? allIds : ownedIds.get(sess.login) || [];
    return send(res, 200, page(ids, url.searchParams));
  }

  if (path === '/api/tasks' && req.method === 'POST') {
    if (sess.role !== 'INITIATOR') return send(res, 403, { status: 403, code: 'FORBIDDEN', message: 'role cannot create', path });
    const key = req.headers['idempotency-key'];
    if (!key) return send(res, 400, { status: 400, code: 'VALIDATION', message: 'Idempotency-Key required', path });
    let raw = '';
    req.on('data', (c) => (raw += c));
    return req.on('end', () => {
      const prev = idem.get(key);
      if (prev) {
        if (prev.body === raw) return send(res, 200, prev.task);
        return send(res, 409, { status: 409, code: 'IDEMPOTENCY_CONFLICT', message: 'key reused with different body', path });
      }
      let parsed;
      try {
        parsed = JSON.parse(raw);
      } catch (e) {
        return send(res, 400, { status: 400, code: 'VALIDATION', message: 'bad json', path });
      }
      if (!parsed.title || !parsed.description || !parsed.draftId) {
        return send(res, 422, { status: 422, code: 'VALIDATION', message: 'title/description/draftId required', path });
      }
      const id = randomUUID();
      const task = {
        businessTaskId: id,
        title: parsed.title,
        description: parsed.description,
        createdAt: new Date().toISOString(),
        initiatorLogin: sess.login,
        userStatus: 'SENDING',
        exchangeState: 'PENDING',
        actualOutcome: null,
        correctedFromTaskId: null,
      };
      tasks.set(id, task);
      idem.set(key, { body: raw, task });
      allIds.push(id);
      if (!ownedIds.has(sess.login)) ownedIds.set(sess.login, []);
      ownedIds.get(sess.login).push(id);
      return send(res, 201, task);
    });
  }

  if (taskHistory && req.method === 'GET') {
    return send(res, 200, {
      content: [
        { event: 'CREATED', at: '2026-12-01T10:00:00Z' },
        { event: 'DELIVERY_CONFIRMED', at: '2026-12-01T10:00:05Z' },
        { event: 'RESULT_RECEIVED', at: '2026-12-01T10:00:09Z' },
      ],
      page: 0,
      size: 20,
      totalElements: 3,
      totalPages: 1,
    });
  }

  if (taskCard && req.method === 'GET') {
    const t = tasks.get(taskCard[1]);
    if (!t) return send(res, 404, { status: 404, code: 'NOT_FOUND', message: 'no such task', path });
    if (sess.role === 'INITIATOR' && t.initiatorLogin !== sess.login) {
      return send(res, 404, { status: 404, code: 'NOT_FOUND', message: 'not yours', path });
    }
    return send(res, 200, Object.assign({}, t, { acceptance: { confirmed: true }, requiredAction: null, actualResult: null }));
  }

  if (path === '/api/reports/executions' && req.method === 'GET') {
    return send(res, 200, page(allIds.slice(0, 4800), url.searchParams));
  }
  if (path === '/api/reports/executions.csv' && req.method === 'GET') {
    res.writeHead(200, { 'Content-Type': 'text/csv' });
    return res.end('businessTaskId,title,outcome\n' + allIds.slice(0, 10).map((id) => `${id},x,SUCCESS`).join('\n') + '\n');
  }
  if (path === '/api/dashboard' && req.method === 'GET') {
    if (sess.role !== 'MANAGER') return send(res, 403, { status: 403, code: 'FORBIDDEN', message: 'manager only', path });
    return send(res, 200, { total: SEEDED_TASKS, pending: 10, actionRequired: 5, closedByOperator: 3, actualSuccess: 4800, actualError: 20 });
  }

  // Операторские read-only представления
  if (path === '/api/operator/tasks' && req.method === 'GET') {
    if (sess.role !== 'OPERATOR') return send(res, 403, { status: 403, code: 'FORBIDDEN', message: 'operator only', path });
    return send(res, 200, page(allIds, url.searchParams));
  }
  const opCard = /^\/api\/operator\/tasks\/([0-9a-f-]{36})$/.exec(path);
  const opOps = /^\/api\/operator\/tasks\/([0-9a-f-]{36})\/operations$/.exec(path);
  const opResults = /^\/api\/operator\/tasks\/([0-9a-f-]{36})\/results$/.exec(path);
  if (opCard && req.method === 'GET') {
    if (sess.role !== 'OPERATOR') return send(res, 403, { status: 403, code: 'FORBIDDEN', message: 'operator only', path });
    if (!tasks.has(opCard[1])) return send(res, 404, { status: 404, code: 'NOT_FOUND', message: 'no such task', path });
    return send(res, 200, Object.assign({}, taskItem(opCard[1]), { nextAttemptAt: null, deliveryCount: 1, manuallyClosed: false }));
  }
  if (opOps && req.method === 'GET') {
    if (sess.role !== 'OPERATOR') return send(res, 403, { status: 403, code: 'FORBIDDEN', message: 'operator only', path });
    return send(res, 200, { content: [{ operationId: randomUUID(), correlationId: randomUUID(), durationMs: 12 }], page: 0, size: 20, totalElements: 1, totalPages: 1 });
  }
  if (opResults && req.method === 'GET') {
    if (sess.role !== 'OPERATOR') return send(res, 403, { status: 403, code: 'FORBIDDEN', message: 'operator only', path });
    return send(res, 200, { content: [{ resultId: randomUUID(), outcome: 'SUCCESS' }], page: 0, size: 20, totalElements: 1, totalPages: 1 });
  }
  if (path === '/api/operator/inbound-errors' && req.method === 'GET') {
    if (sess.role !== 'OPERATOR') return send(res, 403, { status: 403, code: 'FORBIDDEN', message: 'operator only', path });
    return send(res, 200, { content: [], page: 0, size: 20, totalElements: 0, totalPages: 0 });
  }
  if (path === '/api/operator/reconciliation/runs' && req.method === 'GET') {
    if (sess.role !== 'OPERATOR') return send(res, 403, { status: 403, code: 'FORBIDDEN', message: 'operator only', path });
    return send(res, 200, { content: [], page: 0, size: 20, totalElements: 0, totalPages: 0 });
  }
  if (path === '/api/external-service/state' && req.method === 'GET') {
    return send(res, 200, { activeScenario: 'NORMAL', available: true });
  }

  return send(res, 404, { status: 404, code: 'NOT_FOUND', message: 'mock has no route', path });
});

server.listen(PORT, '127.0.0.1', () => {
  console.log(`mock backend listening on 127.0.0.1:${PORT} (seeded tasks: ${SEEDED_TASKS})`);
});
