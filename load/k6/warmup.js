// Warmup П18: отдельный короткий прогон разогрева до измерительного окна.
// Та же ролевая модель 14/4/2, но только read/history-операции: warmup не
// создаёт задания, поэтому перед измерением остаются ровно 5000 исходных записей.
// Кастомные измерительные метрики и пороги не пишутся: в raw-файл warm-up
// попадают только штатные метрики k6. Параметры (длительность, think time)
// публикуются в run-config.json основного прогона. НЕ является частью
// измеряемых 15 минут и не подменяет их.

import { runWindow, setupSessions, BASE_URL, RUN_TAG } from './scenario.js';
import { TOTAL_VUS } from './accounts.js';

export const options = {
  scenarios: {
    warmup: {
      executor: 'constant-vus',
      vus: TOTAL_VUS,
      duration: __ENV.P18_WARMUP_DURATION || '30s',
      exec: 'warmup',
    },
  },
  thresholds: {},
  tags: { script: 'p18-warmup', run_id: RUN_TAG, base_url: BASE_URL },
  setupTimeout: '3m',
  teardownTimeout: '1m',
};

export function setup() {
  return setupSessions();
}

export function warmup(data) {
  runWindow('warmup', data, false, true);
}
