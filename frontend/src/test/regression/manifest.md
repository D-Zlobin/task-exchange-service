# WP-06-04. Frontend-регресс основного SPA — manifest

Роль: QA-engineer. Владение: только `frontend/src/test/regression/**`.
Исходные отчёты: `frontend/test-results/step6/wp06-04/<attempt>/` (штатные репортёры
Vitest: JSON + консольный вывод). Production API вне тестового контура не подменялся;
HTTP замокан только внутри unit/component tests через `vi.stubGlobal('fetch')`.

Профильные команды (cwd = `frontend`):

```bash
npm test -- --run src/test/regression
npm test -- --run
npm run types:check
npm run build
```

## Что добавлено в WP-06-04 (ID S06-WP06-04-<nn>)

Новые проверки закрывают пробелы существующего набора шагов 1–5, а не дублируют его:

| ID | Файл | Проверка | Связь |
| --- | --- | --- | --- |
| S06-WP06-04-01 | `app-shell-layout.test.tsx` | У каждой роли ровно один ориентир навигации, контент внутри `.app-content`, пункты меню фокусируемы | П17.9 |
| S06-WP06-04-02 | `app-shell-layout.test.tsx` | Ключевые страницы инициатора и оператора не фиксируют ширину инлайн-стилями | П17.9 |
| S06-WP06-04-03 | `app-shell-layout.test.tsx` | Инварианты текучей раскладки в CSS: flex-wrap навигации/фильтров, max-width вместо min-width, overflow-x для длинных блоков | П17.9 |
| S06-WP06-04-04 | `keyboard-forms.test.tsx` | Форма входа отправляется submit-событием (Enter) с теми же учётными данными | П17.9 |
| S06-WP06-04-05 | `keyboard-forms.test.tsx` | Форма черновика отправляется submit-событием с ключом восстановленного черновика | П17.9, П03.6 |
| S06-WP06-04-06 | `keyboard-forms.test.tsx` | Форма ручного закрытия оператора отправляется submit-событием с причиной и ключом | П17.9, П10.3 |
| S06-WP06-04-07 | `keyboard-forms.test.tsx` | Форма ручного разрешения входящей ошибки отправляется submit-событием | П17.9, П09.4 |
| S06-WP06-04-08 | `keyboard-forms.test.tsx` | Интерактивные элементы реестров инициатора и оператора фокусируемы | П17.9 |
| S06-WP06-04-09 | `session-expiry.test.tsx` | 401 на реестре инициатора — явная ошибка контракта без подмены пустым списком, повтор перечитывает тот же запрос | П02 |
| S06-WP06-04-10 | `session-expiry.test.tsx` | 401 при опросе карточки оператора заменяет данные явной ошибкой без устаревшей выдачи | П02, П19 |

## Сопоставление покрытия WP-06-04 с существующим набором

Нижние области покрыты наборами шагов 1–5 в `frontend/src/test/`; WP-06-04 их не
дублирует. Проверки поведенческие (запросы, состояния, тексты), не только наличие кнопок.

| Область WP-06-04 | Существующее покрытие |
| --- | --- |
| login/logout/role menus/session errors | `login-page.test.tsx`, `auth-session.test.tsx`, `app-routing.test.tsx` + S06-WP06-04-04, S06-WP06-04-09/10 |
| draft/localStorage/tabs/keys/recovery | `initiator-draft/draft-storage.test.ts`, `initiator-draft-form.test.tsx`, `initiator-task-new-page.test.tsx` + S06-WP06-04-05 |
| create/list/detail/filters/pagination | `initiator-tasks/*.test.tsx`, `operator-tasks/operator-task-list.test.tsx` |
| полная status matrix приём/действие/факт | `initiator-task-details-status-matrix.test.tsx`, `initiator-task-details.test.tsx` |
| operator operations/results/retry/close/reconciliation/inbound errors | `operator-task-details.test.tsx`, `operator-task-actions.test.tsx`, `reconciliation/reconciliation-page.test.tsx`, `inbound-errors/*.test.tsx` + S06-WP06-04-06/07 |
| reports/CSV/dashboard/manager read-only | `reports/*.test.tsx`, `manager-dashboard/*.test.tsx`, `manager-readonly/*.test.tsx` |
| external journals/emulator unavailable/last-success | `external-service/*.test.tsx` |
| loading/empty/error/refetch/polling stop | `query-states.test.tsx`, `use-api-query.test.tsx`, `polling.test.tsx` + per-page состояния |
| 1280px component layout и keyboard | Playwright WP-05-03 (реальная геометрия 1280×800); на уровне компонентов — S06-WP06-04-01…03, 04-08 |

## Ограничения

- Полная геометрия 1280×800 (переносы, скролл) проверяется Playwright (WP-05-03);
  jsdom не вычисляет раскладку, компонентные тесты фиксируют разметочные
  предпосылки текучей вёрстки и клавиатурные контракты форм.
- Полный П01 и П18 WP-06-04 не заявляет; это регрессионный профиль П19.
