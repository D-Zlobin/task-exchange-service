// Общая логика сценариев П18: реальные серверные сессии (вход в setup()),
// ролевые операции, ротация 60/30/10, метрики. Используется двумя тонкими
// входными скриптами:
//   - k6/p18-profile.js — измеряемый прогон (20 VU, 15 минут, window=measure);
//   - k6/warmup.js      — отдельный короткий прогон разогрева (window=warmup,
//                         кастомные измерительные метрики не пишет).
// Раздельные запуски выбраны осознанно: при одном процессе k6 с двумя
// сценариями идентификаторы VU выделяются из общего пула и ролевое
// распределение 14/4/2 по id VU не гарантируется; в каждом отдельном
// запуске единственный сценарий получает VU с id 1..20, что даёт точные
// 14/4/2, и raw-файл измерения содержит только измеряемое окно.

import http from 'k6/http';
import exec from 'k6/execution';
import { sleep } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';
import { accountForSlot, categoryForIteration, slotForVuId, TOTAL_VUS } from './accounts.js';
import { fnv1a, uuidv4 } from './uuid.js';

export const BASE_URL = (__ENV.P18_BASE_URL || 'http://backend:8080').replace(/\/+$/, '');
export const RUN_TAG = __ENV.P18_RUN_TAG || 'local-run';
export const REQUEST_TIMEOUT = __ENV.P18_REQUEST_TIMEOUT || '10s';
export const CREATE_MAX_ATTEMPTS = Number(__ENV.P18_CREATE_MAX_ATTEMPTS || '2');
export const THINK_MIN = Number(__ENV.P18_THINK_TIME_MIN || '1');
export const THINK_MAX = Number(__ENV.P18_THINK_TIME_MAX || '3');

const LOGIN_HEADERS = { 'Content-Type': 'application/json' };
const JSON_HEADERS = { 'Content-Type': 'application/json' };

export const metrics = {
  readDuration: new Trend('p18_read_duration'),
  createDuration: new Trend('p18_create_duration'),
  historyDuration: new Trend('p18_history_report_duration'),
  measuredRequests: new Counter('p18_measured_requests'),
  scheduledOps: new Counter('p18_scheduled_ops'),
  confirmedCreates: new Counter('p18_confirmed_creates'),
  measuredErrors: new Counter('p18_measured_errors'),
  apiErrorRate: new Rate('p18_api_error_rate'),
};

export function measurementThresholds(forceFailing) {
  if (forceFailing) {
    // Негативная проверка: заведомо невыполнимые пороги, k6 обязан выйти
    // ненулевым кодом. Не использовать для реального П18.
    return {
      p18_read_duration: ['p(95)<=0'],
      p18_create_duration: ['p(95)<=0'],
      p18_history_report_duration: ['p(95)<=0'],
      p18_api_error_rate: ['rate<0'],
    };
  }
  return {
    p18_read_duration: ['p(95)<=500'],
    p18_create_duration: ['p(95)<=1000'],
    p18_history_report_duration: ['p(95)<=500'],
    p18_api_error_rate: ['rate<0.01'],
  };
}

// ---------------------------------------------------------------------------
// Setup: реальные входы всех 20 учётных записей ДО измерительного окна.
// Значения cookie используются только в памяти процесса k6 и не попадают в
// сохраняемые артефакты (raw JSON, summary, логи).
// ---------------------------------------------------------------------------

export function setupSessions() {
  const jar = http.cookieJar();
  const sessions = [];
  for (let slot = 0; slot < TOTAL_VUS; slot++) {
    const account = accountForSlot(slot);
    // Login с чужой cookie отзывает предыдущую сессию на backend.
    jar.clear(BASE_URL);
    const res = http.post(
      `${BASE_URL}/api/auth/login`,
      JSON.stringify({ login: account.login, password: account.password }),
      { headers: LOGIN_HEADERS, tags: { window: 'setup', op: 'login' }, timeout: REQUEST_TIMEOUT, jar: jar }
    );
    if (res === null || res.status !== 200) {
      const status = res === null ? 'network error' : String(res.status);
      exec.test.abort(`setup login failed for ${account.login}: ${status}`);
    }
    const cookies = res.cookies['SECREATE_SESSION'];
    if (!cookies || !cookies[0] || !cookies[0].value) {
      exec.test.abort(`login for ${account.login} did not set SECREATE_SESSION cookie`);
    }
    sessions.push({ slot: slot, login: account.login, role: account.role, cookie: cookies[0].value });
  }
  return { sessions: sessions, setupFinishedAt: new Date().toISOString() };
}

// ---------------------------------------------------------------------------
// Состояние VU (модульная область видимости k6 изолирована на один VU).
// ---------------------------------------------------------------------------

const vu = {
  window: null,
  iteration: 0,
  createSeq: 0,
  cardIds: [],
  session: null,
  vuTag: '0',
};

function ensureWindow(window, data) {
  const slot = slotForVuId(exec.vu.idInTest);
  const session = data.sessions[slot];
  if (!session) {
    exec.test.abort(`no session for slot ${slot} (vu=${exec.vu.idInTest})`);
  }
  // k6 очищает cookie jar VU между итерациями: cookie реальной серверной
  // сессии переустанавливается из per-VU состояния на каждой итерации.
  // Значение получено реальным входом в setup(), хранится только в памяти VU.
  const jar = http.cookieJar();
  jar.set(BASE_URL, 'SECREATE_SESSION', session.cookie);
  // Сравнение только по окну: setup-данные k6 может отдавать VU копиями,
  // поэтому сравнение объектов сессий по ссылке ненадёжно. Слот VU фиксирован
  // (idInTest не меняется), смена окна — единственное основание сброса.
  if (vu.window === window) return;
  vu.window = window;
  vu.iteration = 0;
  vu.cardIds = [];
  vu.createSeq = 0;
  vu.vuTag = String(exec.vu.idInTest);
  vu.session = session;
}

function rememberCardId(id) {
  if (!id) return;
  vu.cardIds.push(id);
  if (vu.cardIds.length > 200) vu.cardIds.shift();
}

function safeJson(res) {
  try {
    return res.json();
  } catch (e) {
    return null;
  }
}

// Сетевой уровень: res === null либо status === 0 (DNS/соединение/таймаут).
// Повтор Idempotency-Key допускается только для таких ошибок.
function isNetworkError(res) {
  return res === null || res.status === 0;
}

function responseFailed(res) {
  return isNetworkError(res) || res.status >= 400;
}

function baseTags(window, category, op) {
  return {
    window: window,
    role: vu.session.role,
    category: category,
    op: op,
    vu: vu.vuTag,
  };
}

function recordDuration(category, ms, tags) {
  if (category === 'read') metrics.readDuration.add(ms, tags);
  else if (category === 'create') metrics.createDuration.add(ms, tags);
  else metrics.historyDuration.add(ms, tags); // category === 'history'
}

function finishResponse(res, window, record, category, op, extraTags) {
  const failed = responseFailed(res);
  if (record) {
    const tags = Object.assign(baseTags(window, category, op), extraTags || {});
    metrics.measuredRequests.add(1, tags);
    if (!failed) {
      recordDuration(category, res.timings.duration, Object.assign({}, tags));
      // Помним id только из собственных списков: страницы отчётов могут
      // содержать чужие задания, а карточка чужого задания инициатору
      // недоступна (404). Оператору/руководителю id из их списков читабельны.
      if (extraTags && extraTags.remember_ids === '1') {
        const body = safeJson(res);
        if (body && Array.isArray(body.content)) {
          for (let i = 0; i < body.content.length; i++) {
            const item = body.content[i];
            if (item && item.businessTaskId) rememberCardId(item.businessTaskId);
          }
        }
      }
      if (category === 'create') {
        metrics.confirmedCreates.add(1, { window: window, role: vu.session.role, vu: vu.vuTag });
      }
    } else {
      metrics.measuredErrors.add(1, tags);
    }
  }
  return failed;
}

function doGet(path, window, record, category, op) {
  const res = http.get(`${BASE_URL}${path}`, {
    tags: baseTags(window, category, op),
    timeout: REQUEST_TIMEOUT,
  });
  // remember_ids только для собственных реестров: id из них можно безопасно
  // читать карточкой; страницы отчётов могут содержать чужие задания.
  const remember = op === 'tasks_list' || op === 'operator_tasks_list';
  return finishResponse(res, window, record, category, op, { remember_ids: remember ? '1' : '0' });
}

// ---------------------------------------------------------------------------
// Операция создания задания (INITIATOR). Новые UUID draftId и Idempotency-Key
// на каждое намеренное создание; повтор с тем же ключом — только при сетевой
// ошибке (res === null / status === 0), тело и ключ идентичны. Длительность
// метрики p18_create_duration — только HTTP-ответ создания (201/200),
// асинхронное внешнее исполнение в неё не входит.
// ---------------------------------------------------------------------------

function createTaskOp(window, record) {
  const draftId = uuidv4();
  const idemKey = uuidv4();
  vu.createSeq += 1;
  const title = `П18 нагрузочное задание ${RUN_TAG} vu${vu.vuTag} #${vu.createSeq}`;
  const body = JSON.stringify({
    title: title,
    description: `Нагрузочное задание профиля П18 (run ${RUN_TAG}), последовательный номер ${vu.createSeq} виртуального пользователя ${vu.vuTag}.`,
    draftId: draftId,
  });
  const titleHash = fnv1a(title);
  const headers = Object.assign({ 'Idempotency-Key': idemKey }, JSON_HEADERS);

  // Сетевые retry (res === null / status === 0) повторяют тот же ключ и тело;
  // в измерительные метрики ниже учитывается РОВНО ОДНА намеренная операция
  // создания (итоговая), повторы видны только в штатных метриках k6
  // (http_reqs/http_req_failed с тегами key/draft/attempt).
  let attempt = 0;
  let res = null;
  while (attempt < CREATE_MAX_ATTEMPTS) {
    attempt += 1;
    res = http.post(`${BASE_URL}/api/tasks`, body, {
      tags: Object.assign(baseTags(window, 'create', 'create_task'), {
        key: idemKey,
        draft: draftId,
        attempt: String(attempt),
        title_hash: titleHash,
      }),
      headers: headers,
      timeout: REQUEST_TIMEOUT,
    });
    if (!isNetworkError(res)) break;
  }

  const failed = responseFailed(res);
  if (record) {
    const tags = Object.assign(baseTags(window, 'create', 'create_task'), {
      key: idemKey,
      draft: draftId,
      attempt: String(attempt),
      title_hash: titleHash,
    });
    metrics.measuredRequests.add(1, tags);
    if (!failed) {
      metrics.createDuration.add(res.timings.duration, tags);
      metrics.confirmedCreates.add(1, { window: window, role: vu.session.role, vu: vu.vuTag });
      const details = safeJson(res);
      if (details && details.businessTaskId) rememberCardId(details.businessTaskId);
    } else {
      metrics.measuredErrors.add(1, tags);
    }
  }
  return failed;
}

// ---------------------------------------------------------------------------
// Ролевые сценарии операций. Чтение списков и карточек (category=read),
// создание (category=create, только INITIATOR — расписание accounts.js не
// выдаёт create другим ролям), история и отчёты (category=history).
// Фактические категории HTTP-операций образуют глобальную смесь 60/30/10.
// ---------------------------------------------------------------------------

function initiatorOp(window, record, category, iteration) {
  if (category === 'create') return createTaskOp(window, record);
  if (category === 'history') {
    const cardId = vu.cardIds.length > 0 ? vu.cardIds[Math.floor(Math.random() * vu.cardIds.length)] : null;
    if (cardId && iteration % 2 === 0) return doGet(`/api/tasks/${cardId}/history`, window, record, 'history', 'task_history');
    if (iteration % 4 === 3) return doGet('/api/reports/executions.csv?scope=mine', window, record, 'history', 'report_csv');
    return doGet(`/api/reports/executions?page=0&size=20`, window, record, 'history', 'report_json');
  }
  if (iteration % 3 !== 2) {
    return doGet(`/api/tasks?page=0&size=20`, window, record, 'read', 'tasks_list');
  }
  const cardId = vu.cardIds.length > 0 ? vu.cardIds[Math.floor(Math.random() * vu.cardIds.length)] : null;
  if (!cardId) return doGet('/api/tasks?page=0&size=20', window, record, 'read', 'tasks_list');
  return doGet(`/api/tasks/${cardId}`, window, record, 'read', 'task_card');
}

function operatorOp(window, record, category, iteration) {
  if (category === 'history') {
    const cardId = vu.cardIds.length > 0 ? vu.cardIds[Math.floor(Math.random() * vu.cardIds.length)] : null;
    const variant = iteration % 4;
    if (cardId && variant === 0) return doGet(`/api/operator/tasks/${cardId}/operations`, window, record, 'history', 'operator_operations');
    if (cardId && variant === 1) return doGet(`/api/operator/tasks/${cardId}/results`, window, record, 'history', 'operator_results');
    if (variant === 2) return doGet('/api/operator/inbound-errors?page=0&size=20', window, record, 'history', 'inbound_errors');
    return doGet(`/api/reports/executions?page=0&size=20`, window, record, 'history', 'report_json');
  }
  if (iteration % 3 !== 2) {
    return doGet('/api/operator/tasks?page=0&size=20', window, record, 'read', 'operator_tasks_list');
  }
  const cardId = vu.cardIds.length > 0 ? vu.cardIds[Math.floor(Math.random() * vu.cardIds.length)] : null;
  if (!cardId) return doGet('/api/operator/tasks?page=0&size=20', window, record, 'read', 'operator_tasks_list');
  return doGet(`/api/operator/tasks/${cardId}`, window, record, 'read', 'operator_task_card');
}

function managerOp(window, record, category, iteration) {
  if (category === 'history') {
    const cardId = vu.cardIds.length > 0 ? vu.cardIds[Math.floor(Math.random() * vu.cardIds.length)] : null;
    if (cardId && iteration % 2 === 0) return doGet(`/api/tasks/${cardId}/history`, window, record, 'history', 'task_history');
    if (iteration % 4 === 3) return doGet('/api/dashboard', window, record, 'history', 'dashboard');
    return doGet('/api/reports/executions?page=0&size=20', window, record, 'history', 'report_json');
  }
  if (iteration % 10 === 5) {
    return doGet('/api/dashboard', window, record, 'read', 'dashboard');
  }
  if (iteration % 3 !== 2) {
    return doGet('/api/tasks?page=0&size=20', window, record, 'read', 'tasks_list');
  }
  const cardId = vu.cardIds.length > 0 ? vu.cardIds[Math.floor(Math.random() * vu.cardIds.length)] : null;
  if (!cardId) return doGet('/api/tasks?page=0&size=20', window, record, 'read', 'tasks_list');
  return doGet(`/api/tasks/${cardId}`, window, record, 'read', 'task_card');
}

const ROLE_OPS = { INITIATOR: initiatorOp, OPERATOR: operatorOp, MANAGER: managerOp };

function executeOp(window, record, category, iteration) {
  return ROLE_OPS[vu.session.role](window, record, category, iteration);
}

export function runWindow(window, data, record, readOnly = false) {
  ensureWindow(window, data);
  const iteration = vu.iteration;
  vu.iteration += 1;
  // Ролевое расписание (accounts.js): фактическая категория итерации;
  // подмен нет — расписание само даёт глобальную смесь 60/30/10.
  const category = categoryForIteration(vu.session.role, iteration);
  const executed = readOnly && category === 'create' ? 'read' : category;
  metrics.scheduledOps.add(1, {
    window: window,
    role: vu.session.role,
    category: executed,
    vu: vu.vuTag,
  });

  let failed = false;
  try {
    failed = executeOp(window, record, executed, iteration);
  } catch (e) {
    failed = true;
    if (record) {
      const tags = baseTags(window, category, 'unexpected_exception');
      metrics.measuredRequests.add(1, tags);
      metrics.measuredErrors.add(1, tags);
    }
  }
  if (record) metrics.apiErrorRate.add(failed);
  sleep(THINK_MIN + Math.random() * Math.max(0, THINK_MAX - THINK_MIN));
}
