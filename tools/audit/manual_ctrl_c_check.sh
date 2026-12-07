#!/usr/bin/env bash
# Ручная проверка 9.5: прерывание Ctrl+C в TUI, запущенном через обёртку аудита.
# Запуск: bash tools/audit/manual_ctrl_c_check.sh
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd -P)"
cd "$ROOT"

cat <<'STEPS'
Шаги проверки:
  1) В открывшемся TUI отправьте безопасное задание,
     например: «Ответь одной короткой фразой».
  2) Во время ответа один раз нажмите Ctrl+C.
  3) Дождитесь реакции на прерывание.
  4) Штатно завершите CLI (команда /exit).
STEPS

python3 tools/audit/audit_run.py \
  --task "Ручная проверка Ctrl+C" \
  --stage telemetry-smoke-test

echo
echo "Прогон завершён. Вернитесь к агенту — он проверит события Interrupt/SessionEnd."
