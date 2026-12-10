// Preflight П18: шлюз перед эталонным прогоном. Выполняется отдельным
// коротким запуском k6 в том же контейнере/сети, что и основной профиль.
// Проверяет условия измерения ДО старта 15-минутного окна:
//   1. backend жив (actuator health UP);
//   2. все 20 нагрузочных учётных записей могут войти (реальные логины);
//   3. основной реестр содержит ровно P18_EXPECTED_TASKS (по умолчанию 5000)
//      исходных заданий — manager- и operator-сессиями, независимо;
//   4. эмулятор штатно доступен через read-only прокси И активен пресет
//      NORMAL (условие П18 — без намеренно включённого сбоя эмулятора).
// Ненулевой код выхода при любом нарушении; retry нет.
//
// Значения cookie берутся из ответов входов. http.cookieJar() возвращает
// единственный jar VU, поэтому перед каждой проверкой в него устанавливается
// cookie нужной роли; параллельных запросов в preflight нет.

import http from 'k6/http';
import exec from 'k6/execution';
import { check } from 'k6';
import { accountForSlot, TOTAL_VUS } from './accounts.js';

const BASE_URL = (__ENV.P18_BASE_URL || 'http://backend:8080').replace(/\/+$/, '');
const EXPECTED_TASKS = Number(__ENV.P18_EXPECTED_TASKS || '5000');
const TIMEOUT = __ENV.P18_REQUEST_TIMEOUT || '10s';

export const options = {
  vus: 1,
  iterations: 1,
  setupTimeout: '3m',
  thresholds: {
    checks: ['rate==1.0'],
  },
  tags: { script: 'p18-preflight' },
};

function login(loginName, password) {
  // Не предъявляем сессию предыдущего пользователя: backend отзывает её при
  // новом входе. Все 20 независимых сессий должны остаться действующими.
  http.cookieJar().clear(BASE_URL);
  const res = http.post(
    `${BASE_URL}/api/auth/login`,
    JSON.stringify({ login: loginName, password: password }),
    { headers: { 'Content-Type': 'application/json' }, timeout: TIMEOUT }
  );
  if (res === null || res.status !== 200) return null;
  const cookies = res.cookies['SECREATE_SESSION'];
  if (!cookies || !cookies[0] || !cookies[0].value) return null;
  return cookies[0].value;
}

function sessionOptions(cookie) {
  const jar = http.cookieJar();
  jar.set(BASE_URL, 'SECREATE_SESSION', cookie);
  return { jar: jar, timeout: TIMEOUT };
}

function pagedTotal(cookie, path) {
  const res = http.get(`${BASE_URL}${path}`, sessionOptions(cookie));
  if (res === null || res.status !== 200) {
    console.log(`preflight: GET ${path} status=${res === null ? 'network' : res.status}`);
    return null;
  }
  try {
    const body = res.json();
    return typeof body.totalElements === 'number' ? body.totalElements : null;
  } catch (e) {
    return null;
  }
}

export default function () {
  let ok = true;
  const assert = (name, condition) => {
    const passed = check(null, { [name]: () => condition === true });
    if (!passed) ok = false;
  };

  const health = http.get(`${BASE_URL}/actuator/health`, { timeout: TIMEOUT });
  assert('backend health is UP', health !== null && health.status === 200 && /"UP"/.test(health.body));

  // Реальные входы всех 20 учётных записей профиля.
  const sessions = [];
  for (let slot = 0; slot < TOTAL_VUS; slot++) {
    const account = accountForSlot(slot);
    const cookie = login(account.login, account.password);
    assert(`login ${account.login}`, cookie !== null);
    sessions.push({ account: account, cookie: cookie });
  }

  const manager = sessions.find((s) => s.account.role === 'MANAGER');
  const operator = sessions.find((s) => s.account.role === 'OPERATOR');

  const managerTotal = manager && manager.cookie ? pagedTotal(manager.cookie, '/api/tasks?page=0&size=1') : null;
  const operatorTotal = operator && operator.cookie ? pagedTotal(operator.cookie, '/api/operator/tasks?page=0&size=1') : null;
  assert(
    `main registry has exactly ${EXPECTED_TASKS} tasks (manager view)`,
    managerTotal === EXPECTED_TASKS
  );
  assert(
    `operator registry has exactly ${EXPECTED_TASKS} tasks`,
    operatorTotal === EXPECTED_TASKS
  );

  // Эмулятор штатно доступен И работает без намеренного сбоя: условие П18
  // требует пресета NORMAL, иначе прогон не начинается.
  const state = operator && operator.cookie
    ? http.get(`${BASE_URL}/api/external-service/state`, sessionOptions(operator.cookie))
    : null;
  assert('external service reachable via read-only proxy', state !== null && state.status === 200);
  if (state !== null && state.status === 200) {
    try {
      const body = state.json();
      assert('external service activeScenario is NORMAL (no intentional failure)', body.activeScenario === 'NORMAL');
      console.log(`preflight: external service activeScenario=${body.activeScenario}`);
    } catch (e) {
      assert('external service state body is JSON', false);
    }
  }

  console.log(
    `preflight: managerTotal=${managerTotal} operatorTotal=${operatorTotal} expected=${EXPECTED_TASKS}`
  );
  if (!ok) {
    exec.test.abort('P18 preflight failed: environment does not satisfy measurement conditions');
  }
}
