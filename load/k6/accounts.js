// Контракт нагрузочных учётных записей и ролевое расписание операций П18.
// Учётные записи согласованы координатором (STATUS.md, блок «Блокировки и
// требуемые решения»): load-initiator-01…14, load-operator-01…04,
// load-manager-01…02; пароли — load-<role>-password. Владелец внешнего
// сервиса в профиль НЕ входит. Это демонстрационные, не секретные данные.
//
// Расписание операций — РОЛЕВОЕ и даёт ФАКТИЧЕСКУЮ глобальную смесь 60/30/10
// при равном числе итераций VU. Блок расписания — 70 итераций каждого VU:
//   - INITIATOR:    33 read + 30 create + 7 history;
//   - OPERATOR:     63 read +  0 create + 7 history;
//   - MANAGER:      63 read +  0 create + 7 history.
// За полный блок 20 VU: read = 14·33 + 6·63 = 840, create = 14·30 = 420,
// history = 14·7 + 6·7 = 140; 840/420/140 = 1400 = ровно 60/30/10.
// Внутри блока категории равномерно распределены детерминированным
// алгоритмом (максимальный дефицит от идеальной накопительной доли);
// подмены категорий нет — фактические HTTP-операции исполняют расписание.
// Модуль чистый (без зависимостей k6): его импортирует и сценарий, и
// валидатор результатов, поэтому расписание существует в одном экземпляре.

export const TOTAL_VUS = 20;
export const ROLE_SLOTS = Object.freeze({ INITIATOR: 14, OPERATOR: 4, MANAGER: 2 });

// Слоты 0..13 — INITIATOR, 14..17 — OPERATOR, 18..19 — MANAGER.
export const ROLE_BY_SLOT = Object.freeze(
  Array.from({ length: TOTAL_VUS }, (_, slot) => {
    if (slot < 14) return 'INITIATOR';
    if (slot < 18) return 'OPERATOR';
    return 'MANAGER';
  })
);

const FIRST_SLOT_OF_ROLE = Object.freeze({ INITIATOR: 0, OPERATOR: 14, MANAGER: 18 });

export function roleForSlot(slot) {
  return ROLE_BY_SLOT[slot];
}

// Учётная запись слота: slot 0 → load-initiator-01, слот 17 → load-operator-04,
// слот 19 → load-manager-02.
export function accountForSlot(slot) {
  const role = roleForSlot(slot);
  const ordinal = slot - FIRST_SLOT_OF_ROLE[role] + 1;
  const suffix = ('0' + ordinal).slice(-2);
  const lower = role.toLowerCase();
  return {
    slot: slot,
    role: role,
    login: `load-${lower}-${suffix}`,
    password: `load-${lower}-password`,
  };
}

// Детерминированное назначение слота по id VU: любые 20 последовательных
// id VU дают полную систему вычетов по mod 20, поэтому в отдельном запуске
// сценария с ровно 20 VU получается ровно 14/4/2. Фактическое распределение
// всё равно проверяется валидатором по raw output.
export function slotForVuId(vuIdInTest) {
  const mod = ((vuIdInTest - 1) % TOTAL_VUS + TOTAL_VUS) % TOTAL_VUS;
  return mod;
}

export const PATTERN_LENGTH = 70;

function buildRolePattern(readCount, createCount, historyCount) {
  const total = readCount + createCount + historyCount;
  if (total !== PATTERN_LENGTH) {
    throw new Error(`role pattern must sum to ${PATTERN_LENGTH}, got ${total}`);
  }
  const counts = { create: createCount, history: historyCount, read: readCount };
  const placed = { create: 0, history: 0, read: 0 };
  const pattern = [];
  for (let i = 0; i < total; i++) {
    let best = null;
    let bestDeficit = -Infinity;
    for (const cat of ['create', 'history', 'read']) {
      if (placed[cat] >= counts[cat]) continue;
      const ideal = (counts[cat] * (i + 1)) / total;
      const deficit = ideal - placed[cat];
      if (deficit > bestDeficit + 1e-9) {
        bestDeficit = deficit;
        best = cat;
      }
    }
    pattern.push(best);
    placed[best] += 1;
  }
  return Object.freeze(pattern);
}

export const ROLE_PATTERNS = Object.freeze({
  INITIATOR: buildRolePattern(33, 30, 7),
  OPERATOR: buildRolePattern(63, 0, 7),
  MANAGER: buildRolePattern(63, 0, 7),
});

// Плановая (и фактическая) категория итерации VU.
export function categoryForIteration(role, iteration) {
  const pattern = ROLE_PATTERNS[role];
  return pattern[iteration % PATTERN_LENGTH];
}

// Точная гистограмма категорий для n итераций роли (полные блоки + остаток).
// Валидатор сравнивает с ней фактические теги category без допусков.
export function patternHistogram(role, n) {
  const pattern = ROLE_PATTERNS[role];
  const histogram = { read: 0, create: 0, history: 0 };
  for (let i = 0; i < n; i++) {
    histogram[pattern[i % PATTERN_LENGTH]] += 1;
  }
  return histogram;
}
