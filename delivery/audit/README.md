# Session delivery (WP-07-04, step 7)

Очищенная промежуточная поставка материалов агентских сессий Secreate.

- HEAD при сборке: `989b7b814a238d2802cf1871d412245276dca467` (см. manifest.json).
- Структура: `manifest.json`, `registry/{sessions,runs,agents}.jsonl`,
  `manual-interventions.jsonl`, `redactions.jsonl`, `limitations.md`,
  `exports/*.zip`, `SHA256SUMS`.
- Каждый `exports/*.zip` — очищенная копия штатного `kimi export`
  (запускался с `KIMI_CODE_HOME=<project>/.kimi-code-home` и
  `--no-include-global-log`); исходные сырые сессии не редактировались.
- Чтение цепочки: `run_id → session_id → agent_id → event_id → commit`
  (связь commit — по git_head_before/git_head_after обёртки).
- `outcome: unknown` означает отсутствие доказательств успеха/ошибки, а не успех.
- Активные на момент сборки сессии помечены `export.status: unavailable` с причиной.
- Проверка: `python3 scripts/delivery/validate_delivery.py`.
