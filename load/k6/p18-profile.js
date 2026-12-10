// П18 — эталонный измеряемый прогон: ровно 20 одновременных пользователей
// (14 инициаторов, 4 оператора, 2 руководителя) полные 15 минут с плановой
// ротацией операций 60% чтение / 30% создание / 10% история-отчёты.
// Реальные серверные сессии (вход в setup(), cookie SECREATE_SESSION),
// новые UUID draftId и Idempotency-Key на каждое создание (повтор ключа —
// только сетевой retry). Пороги: p95 read ≤ 500 мс, p95 create ≤ 1000 мс,
// p95 history/report ≤ 500 мс, ошибок API < 1%; k6 выходит ненулевым кодом
// при их нарушении. Подтверждённые создания фиксируются в
// p18_confirmed_creates; lost=0 проверяется постобработкой (WP-07-07).
// Warmup выполняется отдельным запуском k6/warmup.js и в это окно не входит.
//
// Профиль описан в load/README.md; общая логика — в k6/scenario.js.

import { measurementThresholds, runWindow, setupSessions, BASE_URL, RUN_TAG } from './scenario.js';
import { TOTAL_VUS } from './accounts.js';

export const options = {
  scenarios: {
    measure: {
      executor: 'constant-vus',
      vus: TOTAL_VUS,
      duration: __ENV.P18_MEASURE_DURATION || '15m',
      exec: 'measure',
    },
  },
  thresholds: measurementThresholds((__ENV.P18_FORCE_FAILING_THRESHOLDS || 'false') === 'true'),
  tags: { script: 'p18-profile', run_id: RUN_TAG, base_url: BASE_URL },
  setupTimeout: '3m',
  teardownTimeout: '1m',
};

export function setup() {
  return setupSessions();
}

export function measure(data) {
  runWindow('measure', data, true);
}
