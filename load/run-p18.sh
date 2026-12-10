#!/usr/bin/env bash
# Эталонный прогон П18: 20 пользователей (14/4/2), полные 15 минут, 60/30/10.
#
# Порядок: preflight (health/логины/ровно 5000 заданий/эмулятор) → фиксация
# environment manifest → основной запуск k6 → валидация raw output.
# Результаты пишутся в уникальный каталог <results-root>/<run-id>/; повторный
# запуск в тот же каталог запрещён. Retry нет; код выхода ненулевой при
# неудаче любого этапа или при нарушении thresholds k6.
#
# Обязательные входы:
#   - поднятый стек проекта (docker compose -p <project> up -d --build) с
#     подготовленными 5000 заданиями и нагрузочными учётными записями;
#   - dataset manifest scripts/demo/dataset-manifest-v1.json (WP-07-01).
#
# Ключевые переменные окружения (все имеют значения по умолчанию):
#   P18_PROJECT           compose project запущенного стека (default secreate-s7a-p18)
#   P18_RESULTS_ROOT      корень результатов (default <repo>/e2e/test-results/step7/p18)
#   P18_MEASURE_DURATION  default 15m (изменение допустимо только для НЕэталонных прогонов)
#   P18_WARMUP_DURATION   default 30s (warmup не входит в измеряемые 15 минут)
#   P18_MODE              p18 (default) | smoke — режим фиксируется в run-config.json
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
cd "${REPO_ROOT}"

P18_PROJECT="${P18_PROJECT:-secreate-s7a-p18}"
P18_MODE="${P18_MODE:-p18}"
P18_MEASURE_DURATION="${P18_MEASURE_DURATION:-15m}"
P18_WARMUP_DURATION="${P18_WARMUP_DURATION:-30s}"
P18_WARMUP_ENABLED="${P18_WARMUP_ENABLED:-true}"
P18_THINK_TIME_MIN="${P18_THINK_TIME_MIN:-1}"
P18_THINK_TIME_MAX="${P18_THINK_TIME_MAX:-3}"
P18_REQUEST_TIMEOUT="${P18_REQUEST_TIMEOUT:-10s}"
P18_CREATE_MAX_ATTEMPTS="${P18_CREATE_MAX_ATTEMPTS:-2}"
P18_EXPECTED_TASKS="${P18_EXPECTED_TASKS:-5000}"
P18_RESULTS_ROOT="${P18_RESULTS_ROOT:-${REPO_ROOT}/e2e/test-results/step7/p18}"
P18_DATASET_MANIFEST="${P18_DATASET_MANIFEST:-${REPO_ROOT}/scripts/demo/dataset-manifest-v1.json}"
P18_BASE_URL="${P18_BASE_URL:-http://backend:8080}"

if ! command -v docker >/dev/null 2>&1; then
  echo "ERROR: docker is not available in this shell." >&2
  echo "Use: sg docker -c 'export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64; bash load/run-p18.sh'" >&2
  exit 2
fi
if ! command -v node >/dev/null 2>&1; then
  echo "ERROR: node (>=18) is required for manifest collection and validators" >&2
  exit 2
fi

GIT_SHA="$(git rev-parse --short HEAD 2>/dev/null || echo nogit)"
GIT_DIRTY="$([[ -n "$(git status --porcelain 2>/dev/null)" ]] && echo true || echo false)"
RUN_ID="${P18_RUN_ID:-$(date -u +%Y%m%dT%H%M%SZ)-${GIT_SHA}}"
[[ "${RUN_ID}" =~ ^[A-Za-z0-9._-]+$ ]] || { echo "ERROR: invalid P18_RUN_ID" >&2; exit 2; }
RESULT_DIR="${P18_RESULTS_ROOT}/${RUN_ID}"
if [ -e "${RESULT_DIR}" ]; then
  echo "ERROR: result directory already exists, refusing to overwrite: ${RESULT_DIR}" >&2
  exit 3
fi
mkdir -p "${RESULT_DIR}/input"
git status --porcelain > "${RESULT_DIR}/source-status.txt" 2>/dev/null || true

if [ ! -f "${P18_DATASET_MANIFEST}" ]; then
  echo "ERROR: dataset manifest not found: ${P18_DATASET_MANIFEST}" >&2
  echo "Prepare the 5000-task dataset first (WP-07-01) or set P18_DATASET_MANIFEST." >&2
  exit 4
fi
cp "${P18_DATASET_MANIFEST}" "${RESULT_DIR}/input/dataset-manifest.json"

cat > "${RESULT_DIR}/run-config.json" <<EOF
{
  "runId": "${RUN_ID}",
  "mode": "${P18_MODE}",
  "composeProject": "${P18_PROJECT}",
  "git": { "sha": "${GIT_SHA}", "dirty": ${GIT_DIRTY} },
  "profile": {
    "baseUrl": "${P18_BASE_URL}",
    "vus": 20,
    "roles": { "INITIATOR": 14, "OPERATOR": 4, "MANAGER": 2 },
    "operationMix": { "read": 0.6, "create": 0.3, "history_report": 0.1 },
    "measureDuration": "${P18_MEASURE_DURATION}",
    "warmupDuration": "${P18_WARMUP_DURATION}",
    "warmupEnabled": ${P18_WARMUP_ENABLED},
    "thinkTimeMinSec": ${P18_THINK_TIME_MIN},
    "thinkTimeMaxSec": ${P18_THINK_TIME_MAX},
    "requestTimeout": "${P18_REQUEST_TIMEOUT}",
    "createMaxAttempts": ${P18_CREATE_MAX_ATTEMPTS},
    "expectedTasks": ${P18_EXPECTED_TASKS},
    "thresholds": { "readP95Ms": 500, "createP95Ms": 1000, "historyP95Ms": 500, "apiErrorRateMax": 0.01, "enforce": $([ "${P18_MODE}" = "p18" ] && echo true || echo false) }
  }
}
EOF

COMPOSE=(docker compose -p "${P18_PROJECT}" -f docker-compose.yml -f load/docker-compose.load.yml)

if [ "${P18_MODE}" = "p18" ]; then
  NETWORK_NAME="${P18_PROJECT}_default"
  NET_INTERNAL="$(docker network inspect -f '{{.Internal}}' "${NETWORK_NAME}" 2>/dev/null || echo missing)"
  if [ "${NET_INTERNAL}" != "true" ]; then
    echo "ERROR: network ${NETWORK_NAME} is not internal (Internal=${NET_INTERNAL})." >&2
    echo "П18 требует закрытой внешней сети: поднимите стек с override" >&2
    echo "  docker compose -p ${P18_PROJECT} -f docker-compose.yml -f load/docker-compose.load.yml up -d --build" >&2
    echo "после подготовки образов/зависимостей (сеть создаётся internal при первом up)." >&2
    exit 8
  fi
  echo "network ${NETWORK_NAME}: internal=true (внешний выход контейнеров закрыт)"
fi

echo "== P18 run ${RUN_ID} (mode=${P18_MODE}) =="
echo "building k6 image..."
"${COMPOSE[@]}" build k6 >/dev/null

echo "== preflight: health, 20 logins, dataset count, emulator =="
set +e
P18_RESULTS_DIR="${RESULT_DIR}" P18_RUN_TAG="${RUN_ID}" \
  "${COMPOSE[@]}" run --rm --user "$(id -u):$(id -g)" --no-deps k6 \
  run --summary-export /results/preflight-summary.json \
  /opt/secreate-load/k6/preflight.js >"${RESULT_DIR}/preflight.log" 2>&1
PREFLIGHT_RC=$?
set -e
if [ "${PREFLIGHT_RC}" -ne 0 ]; then
  echo "ERROR: preflight failed (rc=${PREFLIGHT_RC}); see ${RESULT_DIR}/preflight.log" >&2
  exit 5
fi

echo "== collecting environment manifest =="
node load/tools/collect-environment.mjs \
  --run-id "${RUN_ID}" \
  --project "${P18_PROJECT}" \
  --results-dir "${RESULT_DIR}" \
  --dataset-manifest "${P18_DATASET_MANIFEST}" \
  --repo-root "${REPO_ROOT}"
node load/validators/validate-manifest.mjs "${RESULT_DIR}/environment-manifest.json"

if [ "${P18_WARMUP_ENABLED}" = "true" ]; then
  echo "== warmup run: ${P18_WARMUP_DURATION} (не входит в измеряемые 15 минут) =="
  mkdir -p "${RESULT_DIR}/warmup"
  set +e
  P18_RESULTS_DIR="${RESULT_DIR}" P18_RUN_TAG="${RUN_ID}" \
    "${COMPOSE[@]}" run --rm --user "$(id -u):$(id -g)" --no-deps k6 \
    run --out json=/results/warmup/raw-metrics.jsonl \
    --summary-export /results/warmup/summary.json \
    /opt/secreate-load/k6/warmup.js >"${RESULT_DIR}/warmup/k6.log" 2>&1
  WARMUP_RC=$?
  set -e
  if [ "${WARMUP_RC}" -ne 0 ]; then
    echo "ERROR: warmup run failed (rc=${WARMUP_RC}); see ${RESULT_DIR}/warmup/k6.log" >&2
    exit 7
  fi
fi

PLANNED_START="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
cat > "${RESULT_DIR}/time-bounds.json" <<EOF
{
  "runId": "${RUN_ID}",
  "planned": {
    "preflightFinishedAt": "${PLANNED_START}",
    "measureDuration": "${P18_MEASURE_DURATION}",
    "warmupEnabled": ${P18_WARMUP_ENABLED},
    "note": "setup/login выполняются до сценариев k6; warmup завершается до startTime сценария measure; drain после прогона не входит в измерение"
  }
}
EOF

echo "== main k6 run: 20 VU, ${P18_MEASURE_DURATION} measure window =="
set +e
P18_RESULTS_DIR="${RESULT_DIR}" P18_RUN_TAG="${RUN_ID}" \
  "${COMPOSE[@]}" run --rm --user "$(id -u):$(id -g)" --no-deps k6 \
  run --out json=/results/raw-metrics.jsonl \
  --summary-export /results/summary.json \
  /opt/secreate-load/k6/p18-profile.js >"${RESULT_DIR}/k6.log" 2>&1
K6_RC=$?
set -e
echo "${K6_RC}" > "${RESULT_DIR}/k6-exit-code.txt"
MAIN_END="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

node -e "
const fs = require('fs');
const p = '${RESULT_DIR}/time-bounds.json';
const b = JSON.parse(fs.readFileSync(p, 'utf8'));
b.actual = { mainStartedAt: b.planned.preflightFinishedAt, mainFinishedAt: '${MAIN_END}', k6ExitCode: ${K6_RC} };
fs.writeFileSync(p, JSON.stringify(b, null, 2) + '\n');
"

if [ "${K6_RC}" -ne 0 ]; then
  echo "ERROR: k6 exited with code ${K6_RC} (thresholds breached or run failed); see ${RESULT_DIR}/k6.log" >&2
fi

echo "== validating raw results =="
set +e
node load/validators/validate-run.mjs "${RESULT_DIR}" | tee "${RESULT_DIR}/validator.log"
VAL_RC=$?
set -e

if [ "${K6_RC}" -ne 0 ] || [ "${VAL_RC}" -ne 0 ]; then
  echo "P18 run ${RUN_ID}: FAILED (k6 rc=${K6_RC}, validator rc=${VAL_RC})" >&2
  exit 1
fi
echo "P18 run ${RUN_ID}: PASSED, artifacts at ${RESULT_DIR}"
