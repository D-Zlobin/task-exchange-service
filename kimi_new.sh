#!/usr/bin/env bash
# Новая сессия Kimi Code с аудит-обвязкой (изолированный KIMI_CODE_HOME + журнал).
#
# Использование:
#   ./kimi_new.sh                          # спросит task и stage, откроет TUI
#   ./kimi_new.sh "задача" [stage]         # подставит значения как умолчания в запросе
#   ./kimi_new.sh "задача" dev -- -c       # всё после -- передаётся в kimi
#   ./kimi_new.sh "задача" dev -- -p "промпт" --output-format stream-json
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
cd "$ROOT"

TASK_ARG=""
STAGE_ARG=""
if [ $# -gt 0 ] && [ "$1" != "--" ]; then TASK_ARG="$1"; shift; fi
if [ $# -gt 0 ] && [ "$1" != "--" ]; then STAGE_ARG="$1"; shift; fi
if [ "${1:-}" = "--" ]; then shift; fi

# Интерактивные запросы; аргументы командной строки — значения по умолчанию.
# Без терминала (пайп/скрипт) запросы пропускаются.
if [ -t 0 ]; then
  read -r -p "Задача (task)${TASK_ARG:+ [$TASK_ARG]}: " TASK
  TASK="${TASK:-${TASK_ARG:-сессия без описания}}"
  read -r -p "Этап (stage) [${STAGE_ARG:-dev}]: " STAGE
  STAGE="${STAGE:-${STAGE_ARG:-dev}}"
else
  TASK="${TASK_ARG:-сессия без описания}"
  STAGE="${STAGE_ARG:-dev}"
fi

RC=0
if [ $# -gt 0 ]; then
  python3 tools/audit/audit_run.py --task "$TASK" --stage "$STAGE" -- "$@" || RC=$?
else
  python3 tools/audit/audit_run.py --task "$TASK" --stage "$STAGE" || RC=$?
fi

LATEST="$(ls -t ai-audit/runs | head -1)"
echo
echo "Запуск записан: ai-audit/runs/$LATEST"
exit "$RC"
