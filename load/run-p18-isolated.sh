#!/usr/bin/env bash
# Полный изолированный П18: чистый Compose, seed, 15 минут, drain, cleanup.
# Требует отсутствия любых запущенных Docker-контейнеров (не только
# Compose-стеков): эталонный прогон не делит машину.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
cd "$ROOT"
RUN_ID="${P18_RUN_ID:?Задайте уникальный P18_RUN_ID}"
PROJECT="${P18_PROJECT:-secreate-s7-${RUN_ID,,}}"
RESULTS_ROOT="$ROOT/e2e/test-results/step7/p18"
STACK_DIR="$ROOT/e2e/test-results/step7/p18-stack/$RUN_ID"
RUN_DIR="$RESULTS_ROOT/$RUN_ID"
BACKEND_PORT="${BACKEND_PORT:?Задайте BACKEND_PORT}"
EMULATOR_PORT="${EMULATOR_PORT:?Задайте EMULATOR_PORT}"
FRONTEND_PORT="${FRONTEND_PORT:?Задайте FRONTEND_PORT}"
MAIN_DB_PORT="${MAIN_DB_PORT:?Задайте MAIN_DB_PORT}"
EMULATOR_DB_PORT="${EMULATOR_DB_PORT:?Задайте EMULATOR_DB_PORT}"
DRAIN_TIMEOUT_SECONDS="${P18_DRAIN_TIMEOUT_SECONDS:-900}"

[[ "$RUN_ID" =~ ^[A-Za-z0-9._-]+$ ]] || { echo 'Некорректный P18_RUN_ID' >&2; exit 2; }
[[ "$PROJECT" =~ ^secreate-s7[a-z0-9_-]*$ ]] || { echo 'P18_PROJECT должен начинаться с secreate-s7' >&2; exit 2; }
[[ ! -e "$RUN_DIR" && ! -e "$STACK_DIR" ]] || { echo 'Каталог результатов уже существует' >&2; exit 2; }
mkdir -p "$STACK_DIR"
export BACKEND_PORT EMULATOR_PORT FRONTEND_PORT MAIN_DB_PORT EMULATOR_DB_PORT
COMPOSE=(docker compose -p "$PROJECT" -f docker-compose.yml -f load/docker-compose.load.yml)
CURRENT_STEP=prerequisites
P18_RC=1
DRAIN_RC=1

finish() {
  local original_rc=$?
  trap - EXIT
  set +e
  "${COMPOSE[@]}" logs --no-color >"$STACK_DIR/compose-diagnostics.log" 2>&1
  "${COMPOSE[@]}" down --volumes --remove-orphans >"$STACK_DIR/cleanup.log" 2>&1
  local cleanup_rc=$?
  STACK_DIR="$STACK_DIR" RUN_ID="$RUN_ID" PROJECT="$PROJECT" ORIGINAL_RC="$original_rc" \
    P18_RC="$P18_RC" DRAIN_RC="$DRAIN_RC" CLEANUP_RC="$cleanup_rc" CURRENT_STEP="$CURRENT_STEP" \
    node -e '
      const fs = require("fs");
      const result = {
        testId: "S07-WP07-06-07-P18",
        acceptance: "П18",
        runId: process.env.RUN_ID,
        composeProject: process.env.PROJECT,
        currentStep: process.env.CURRENT_STEP,
        runnerExitCode: Number(process.env.ORIGINAL_RC),
        loadExitCode: Number(process.env.P18_RC),
        drainExitCode: Number(process.env.DRAIN_RC),
        cleanupExitCode: Number(process.env.CLEANUP_RC),
        status: Number(process.env.ORIGINAL_RC) === 0 && Number(process.env.CLEANUP_RC) === 0 ? "passed" : "failed"
      };
      fs.writeFileSync(`${process.env.STACK_DIR}/manifest.json`, JSON.stringify(result, null, 2) + "\n");
    ' >"$STACK_DIR/finalize.log" 2>&1
  local finalize_rc=$?
  if [[ "$original_rc" -eq 0 && ( "$cleanup_rc" -ne 0 || "$finalize_rc" -ne 0 ) ]]; then original_rc=1; fi
  echo "П18 runner rc=$original_rc, cleanup=$cleanup_rc, stack=$STACK_DIR, load=$RUN_DIR"
  exit "$original_rc"
}
trap finish EXIT

command -v docker >/dev/null 2>&1
command -v python3 >/dev/null 2>&1
command -v node >/dev/null 2>&1
docker info >/dev/null
running_containers="$(docker ps --format '{{.Names}}' | sort || true)"
if [[ -n "$running_containers" ]]; then
  echo "Перед эталонным П18 остановите все запущенные Docker-контейнеры (эталонный прогон не делит машину):" >&2
  echo "$running_containers" >&2
  exit 2
fi

{
  echo "runId=$RUN_ID"
  echo "composeProject=$PROJECT"
  echo "gitHead=$(git rev-parse HEAD)"
  echo "startedAt=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "ports=$BACKEND_PORT,$EMULATOR_PORT,$FRONTEND_PORT,$MAIN_DB_PORT,$EMULATOR_DB_PORT"
  nproc
  free -b
  lsblk -d -o NAME,ROTA,TYPE,SIZE,MODEL
  docker --version
  docker compose version
} >"$STACK_DIR/environment.txt"
git status --porcelain >"$STACK_DIR/source-status.txt"

CURRENT_STEP=prepare-images
"${COMPOSE[@]}" pull main-db emulator-db >"$STACK_DIR/pull.log" 2>&1
"${COMPOSE[@]}" build >"$STACK_DIR/build.log" 2>&1

CURRENT_STEP=clean-start
"${COMPOSE[@]}" down --volumes --remove-orphans >"$STACK_DIR/clean-start.log" 2>&1
"${COMPOSE[@]}" up -d >"$STACK_DIR/up.log" 2>&1
for attempt in $(seq 1 90); do
  healthy=0
  for service in main-db emulator-db backend emulator frontend; do
    status="$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$PROJECT-$service-1" 2>/dev/null || true)"
    [[ "$status" == healthy ]] && healthy=$((healthy + 1))
  done
  [[ "$healthy" -eq 5 ]] && break
  sleep 2
done
[[ "$healthy" -eq 5 ]] || { echo 'Не все сервисы healthy' >&2; exit 1; }
"${COMPOSE[@]}" ps --format json >"$STACK_DIR/compose-ps.json"

CURRENT_STEP=seed
python3 scripts/demo/seed_demo_dataset.py --compose-project "$PROJECT" \
  --results-dir "$STACK_DIR/dataset" >"$STACK_DIR/seed.log" 2>&1

CURRENT_STEP=load
set +e
P18_PROJECT="$PROJECT" P18_RUN_ID="$RUN_ID" P18_MODE=p18 \
  P18_RESULTS_ROOT="$RESULTS_ROOT" \
  P18_DATASET_MANIFEST="$STACK_DIR/dataset/dataset-manifest.json" \
  bash load/run-p18.sh >"$STACK_DIR/load.log" 2>&1
P18_RC=$?
set -e
cat "$STACK_DIR/load.log"

CURRENT_STEP=drain
if [[ -f "$RUN_DIR/verdict.json" && -f "$RUN_DIR/raw-metrics.jsonl" ]]; then
  set +e
  python3 load/drain_p18.py --run-dir "$RUN_DIR" --compose-project "$PROJECT" \
    --timeout-seconds "$DRAIN_TIMEOUT_SECONDS" >"$STACK_DIR/drain.log" 2>&1
  DRAIN_RC=$?
  set -e
  cat "$STACK_DIR/drain.log"
else
  echo 'Drain невозможен: отсутствуют verdict/raw k6 output' >&2
fi

if [[ "$P18_RC" -ne 0 || "$DRAIN_RC" -ne 0 ]]; then
  exit 1
fi
CURRENT_STEP=complete
