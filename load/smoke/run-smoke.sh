#!/usr/bin/env bash
# Короткий smoke k6-профиля П18 против локального mock-backend. НЕ подменяет
# 15-минутный эталонный прогон и не публикуется как результат П18.
# Проверяет механику профиля end-to-end: логины/cookie, ротацию 60/30/10,
# роли 14/4/2, ключи идемпотентности, метрики, ненулевой выход k6 при
# заведомо нарушенном threshold (негативный прогон).
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
cd "${REPO_ROOT}"

K6_IMAGE="grafana/k6@sha256:70af91f86cd8e142e0544a4edaf79835a80033f71974b92edd5ac36fd4442a7b"
MOCK_PORT="${P18_MOCK_PORT:-18080}"
MOCK_URL="http://127.0.0.1:${MOCK_PORT}"
SMOKE_ROOT="${P18_SMOKE_RESULTS_ROOT:-${REPO_ROOT}/e2e/test-results/step7/p18-smoke}"
GIT_SHA="$(git rev-parse --short HEAD 2>/dev/null || echo nogit)"
RUN_ID="smoke-$(date -u +%Y%m%dT%H%M%SZ)-${GIT_SHA}"
RUN_DIR="${SMOKE_ROOT}/${RUN_ID}"
if [ -e "${RUN_DIR}" ]; then
  echo "ERROR: smoke directory already exists, refusing to overwrite: ${RUN_DIR}" >&2
  exit 3
fi
mkdir -p "${RUN_DIR}/positive" "${RUN_DIR}/warmup"

SMOKE_MEASURE_DURATION="${P18_SMOKE_MEASURE_DURATION:-30s}"
SMOKE_WARMUP_DURATION="${P18_SMOKE_WARMUP_DURATION:-5s}"

if ! command -v docker >/dev/null 2>&1; then
  echo "ERROR: docker is not available in this shell (use: sg docker -c 'bash $0')" >&2
  exit 2
fi

if ! sg docker -c "docker image inspect '${K6_IMAGE}'" >/dev/null 2>&1; then
  echo "pulling k6 image ${K6_IMAGE} ..."
  sg docker -c "docker pull '${K6_IMAGE}'"
fi

echo "== starting mock backend on ${MOCK_URL} =="
node "${REPO_ROOT}/load/smoke/mock-backend.mjs" &
MOCK_PID=$!
trap 'kill "${MOCK_PID}" 2>/dev/null || true' EXIT

for i in $(seq 1 30); do
  if node -e "fetch('${MOCK_URL}/actuator/health').then(r=>{if(r.status!==200)process.exit(1)}).catch(()=>process.exit(1))" 2>/dev/null; then
    break
  fi
  sleep 0.5
  if [ "${i}" -eq 30 ]; then
    echo "ERROR: mock backend did not start" >&2
    exit 6
  fi
done

cat > "${RUN_DIR}/run-config.json" <<EOF
{
  "runId": "${RUN_ID}",
  "mode": "smoke",
  "composeProject": "smoke-mock",
  "git": { "sha": "${GIT_SHA}" },
  "profile": {
    "baseUrl": "${MOCK_URL}",
    "vus": 20,
    "roles": { "INITIATOR": 14, "OPERATOR": 4, "MANAGER": 2 },
    "operationMix": { "read": 0.6, "create": 0.3, "history_report": 0.1 },
    "measureDuration": "${SMOKE_MEASURE_DURATION}",
    "warmupDuration": "${SMOKE_WARMUP_DURATION}",
    "warmupEnabled": true,
    "thinkTimeMinSec": 0.1,
    "thinkTimeMaxSec": 0.3,
    "requestTimeout": "5s",
    "createMaxAttempts": 2,
    "expectedTasks": 5000,
    "thresholds": { "readP95Ms": 500, "createP95Ms": 1000, "historyP95Ms": 500, "apiErrorRateMax": 0.01, "enforce": false }
  }
}
EOF
cp "${RUN_DIR}/run-config.json" "${RUN_DIR}/positive/run-config.json"

run_k6() {
  local script="$1"; local out_dir="$2"; local force_failing="$3"
  mkdir -p "${out_dir}"
  set +e
  sg docker -c "docker run --rm --network host --user \"$(id -u):$(id -g)\" \
    -v '${out_dir}:/results' \
    -v '${REPO_ROOT}/load:/load:ro' \
    -e P18_BASE_URL='${MOCK_URL}' \
    -e P18_RUN_TAG='${RUN_ID}' \
    -e P18_MEASURE_DURATION='${SMOKE_MEASURE_DURATION}' \
    -e P18_WARMUP_DURATION='${SMOKE_WARMUP_DURATION}' \
    -e P18_THINK_TIME_MIN='0.1' \
    -e P18_THINK_TIME_MAX='0.3' \
    -e P18_REQUEST_TIMEOUT='5s' \
    -e P18_CREATE_MAX_ATTEMPTS='2' \
    -e P18_FORCE_FAILING_THRESHOLDS='${force_failing}' \
    '${K6_IMAGE}' run --out json=/results/raw-metrics.jsonl \
    --summary-export /results/summary.json \
    '${script}'" >"${out_dir}/k6.log" 2>&1
  local rc=$?
  set -e
  echo "${rc}" > "${out_dir}/k6-exit-code.txt"
  return 0
}

echo "== warmup smoke: ${SMOKE_WARMUP_DURATION} =="
run_k6 "/load/k6/warmup.js" "${RUN_DIR}/warmup" false
WARM_RC="$(cat "${RUN_DIR}/warmup/k6-exit-code.txt")"

echo "== positive smoke: ${SMOKE_MEASURE_DURATION} measure window =="
run_k6 "/load/k6/p18-profile.js" "${RUN_DIR}/positive" false
POS_RC="$(cat "${RUN_DIR}/positive/k6-exit-code.txt")"

echo "== negative smoke: forced failing thresholds =="
NEG_DIR="${RUN_DIR}/negative"
run_k6 "/load/k6/p18-profile.js" "${NEG_DIR}" true
NEG_RC="$(cat "${NEG_DIR}/k6-exit-code.txt")"

cat > "${RUN_DIR}/negative-threshold-result.txt" <<EOF
negative threshold check: P18_FORCE_FAILING_THRESHOLDS=true (p95<=0, rate<0)
k6 exit code: ${NEG_RC}
expected: non-zero
EOF

echo "== validating positive run =="
set +e
node "${REPO_ROOT}/load/validators/validate-run.mjs" "${RUN_DIR}/positive" | tee "${RUN_DIR}/validator.log"
VAL_RC=$?
set -e

{
  echo "smoke run: ${RUN_ID}"
  echo "warmup k6 exit code: ${WARM_RC} (expected 0)"
  echo "positive k6 exit code: ${POS_RC} (expected 0)"
  echo "negative k6 exit code: ${NEG_RC} (expected non-zero)"
  echo "validator exit code: ${VAL_RC} (expected 0)"
} | tee "${RUN_DIR}/smoke-report.txt"

OVERALL=0
[ "${WARM_RC}" -eq 0 ] || { echo "smoke FAILED: warmup rc=${WARM_RC}" >&2; OVERALL=1; }
[ "${POS_RC}" -eq 0 ] || { echo "smoke FAILED: positive run rc=${POS_RC}" >&2; OVERALL=1; }
[ "${NEG_RC}" -ne 0 ] || { echo "smoke FAILED: negative run rc=${NEG_RC} (threshold breach must exit non-zero)" >&2; OVERALL=1; }
[ "${VAL_RC}" -eq 0 ] || { echo "smoke FAILED: validator rc=${VAL_RC}" >&2; OVERALL=1; }

if [ "${OVERALL}" -eq 0 ]; then
  echo "smoke PASSED: artifacts at ${RUN_DIR}"
else
  echo "smoke FAILED: artifacts at ${RUN_DIR}" >&2
fi
exit "${OVERALL}"
