#!/usr/bin/env bash

ROOT="$(pwd -P)"
export KIMI_CODE_HOME="$ROOT/.kimi-code-home"

touch "$ROOT/.gitignore"
grep -qxF '.kimi-code-home/' "$ROOT/.gitignore" || \
  printf '%s\n' '.kimi-code-home/' >> "$ROOT/.gitignore"
grep -qxF 'ai-audit/' "$ROOT/.gitignore" || \
  printf '%s\n' 'ai-audit/' >> "$ROOT/.gitignore"

mkdir -p "$KIMI_CODE_HOME" "$ROOT/ai-audit"
chmod 700 "$KIMI_CODE_HOME" 2>/dev/null || true

RUN_ID="$(python3 -c 'import uuid; print(uuid.uuid4())')"
RUN_DIR="$ROOT/ai-audit/runs/$RUN_ID"
mkdir -p "$RUN_DIR"

export KIMI_RUN_ID="$RUN_ID"
printf '%s' "$RUN_ID" > "$RUN_DIR/run_id.txt"
printf '%s' 'bootstrap' > "$RUN_DIR/stage.txt"
printf '%s' 'Настройка и проверка аудита Kimi Code' > "$RUN_DIR/task.txt"
python3 -c 'from datetime import datetime; print(datetime.now().astimezone().isoformat())' \
  > "$RUN_DIR/started_at.txt"
kimi --version > "$RUN_DIR/tool_version.txt"
git rev-parse HEAD > "$RUN_DIR/git_head_before.txt" 2>/dev/null || true

kimi
RC=$?

python3 -c 'from datetime import datetime; print(datetime.now().astimezone().isoformat())' \
  > "$RUN_DIR/ended_at.txt"
printf '%s\n' "$RC" > "$RUN_DIR/exit-code.txt"
git rev-parse HEAD > "$RUN_DIR/git_head_after.txt" 2>/dev/null || true
