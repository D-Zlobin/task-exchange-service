import { useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { managementApi, type AuditAction } from '../api/client'
import { EmptyBlock, ErrorBlock, LoadingBlock } from '../components/QueryStateView'
import {
  AUDIT_ACTION_LABELS,
  AUDIT_ACTION_TONES,
  AUDIT_ACTOR_KIND_LABELS,
  AUDIT_ACTOR_KIND_TONES,
} from '../features/external-audit/labels'
import { Badge } from '../features/owner-registry/Badge'
import { formatUtcDateTime } from '../features/owner-registry/format'
import { Pagination } from '../features/owner-registry/Pagination'
import { SortableTh } from '../features/owner-registry/SortableTh'
import { AUDIT_SORT_FIELDS, formatSort, parseSort } from '../features/owner-registry/sort'
import { resultHighlightPath } from '../features/result-release/highlight'
import { scenarioLabel } from '../features/scenario/presets'
import { useManagementQuery } from '../hooks/useManagementQuery'

export const AUDIT_PAGE_SIZE = 10

const ACTIONS = Object.keys(AUDIT_ACTION_LABELS) as AuditAction[]

/**
 * Результаты, созданные или доставленные действием, — ссылки на журнал
 * результатов с подсветкой записи (отдельного endpoint детальной записи
 * результата нет). Для RESULTS_RELEASED список сохраняет порядок команды;
 * намеренный повтор resultId помечается как дубль.
 */
function AuditResultLinks({ resultIds }: { resultIds?: string[] | null }) {
  if (!resultIds || resultIds.length === 0) {
    return <>—</>
  }
  const occurrences = new Map<string, number>()
  return (
    <ol className="audit-result-links">
      {resultIds.map((resultId, index) => {
        const occurrence = (occurrences.get(resultId) ?? 0) + 1
        occurrences.set(resultId, occurrence)
        return (
          <li key={`${resultId}-${index}`}>
            <Link to={resultHighlightPath(resultId)}>
              <code>{resultId}</code>
            </Link>
            {occurrence > 1 && <span className="audit-result-links__dup"> — дубль</span>}
          </li>
        )
      })}
    </ol>
  )
}

/**
 * Внешний аудит действий владельца (WP-04-14, GET /management/api/audit):
 * смены пресета (SCENARIO_CHANGED), создание исправленных результатов
 * (CORRECTED_RESULT_CREATED), ручные доставки (RESULTS_RELEASED, автор USER) и
 * автоматические доставки (RESULT_DELIVERED, автор SYSTEM). Журнал append-only
 * и доступен только для чтения: ни записи аудита, ни результаты, ни счётчик
 * исполнений, ни прошлые попытки доставки через консоль не редактируются, а
 * основной backend авторство подменить не может. Фильтр по типу действия,
 * контрактная сортировка (occurredAt, auditId, actor) и пагинация; ошибки
 * чтения показываются отдельно от пустых состояний.
 */
export default function AuditPage() {
  const [searchParams] = useSearchParams()
  const [action, setAction] = useState<AuditAction | ''>(() => {
    const raw = searchParams.get('action')
    return ACTIONS.includes(raw as AuditAction) ? (raw as AuditAction) : ''
  })
  const [sort, setSort] = useState(() => parseSort(searchParams.get('sort'), AUDIT_SORT_FIELDS))
  const [page, setPage] = useState(0)

  const { state, reload } = useManagementQuery(
    () =>
      managementApi.listAudit({
        action: action || undefined,
        page,
        size: AUDIT_PAGE_SIZE,
        sort: formatSort(sort),
      }),
    [action, sort.field, sort.direction, page],
  )

  function applySort(next: Parameters<typeof setSort>[0]) {
    setSort(next)
    setPage(0)
  }

  return (
    <section>
      <h1>Внешний аудит действий</h1>
      <p className="page-note">
        Append-only журнал действий владельца и автоматических доставок эмулятора: смены пресета,
        создание исправленных результатов, ручные доставки (автор USER) и автоматические доставки
        результатов (автор SYSTEM). Записи только добавляются: аудит, результаты, счётчик исполнений
        и прошлые попытки доставки через консоль не редактируются, а основной backend авторство
        подменить не может. Ссылки resultId открывают журнал результатов с подсветкой записи.
      </p>

      <div className="filter-bar">
        <label className="field">
          <span>Действие</span>
          <select
            name="action"
            value={action}
            onChange={(event) => {
              setAction(event.target.value === '' ? '' : (event.target.value as AuditAction))
              setPage(0)
            }}
          >
            <option value="">Все действия</option>
            {ACTIONS.map((item) => (
              <option key={item} value={item}>
                {AUDIT_ACTION_LABELS[item]}
              </option>
            ))}
          </select>
        </label>
      </div>

      {state.status === 'loading' && <LoadingBlock label="Загрузка внешнего аудита…" />}
      {state.status === 'error' && <ErrorBlock error={state.error} onRetry={reload} />}
      {state.status === 'success' && state.data.content.length === 0 && (
        <EmptyBlock
          label={
            action !== ''
              ? 'По заданным фильтрам записи аудита не найдены.'
              : 'Журнал аудита пуст: действий владельца и автоматических доставок ещё не зафиксировано.'
          }
        />
      )}
      {state.status === 'success' && state.data.content.length > 0 && (
        <>
          <div className="table-wrap">
            <table className="data-table">
              <thead>
                <tr>
                  <SortableTh field="auditId" label="Запись" sort={sort} onSortChange={applySort} />
                  <SortableTh field="occurredAt" label="Время" sort={sort} onSortChange={applySort} />
                  <SortableTh field="actor" label="Автор" sort={sort} onSortChange={applySort} />
                  <th>Действие</th>
                  <th>Пресет</th>
                  <th>Результаты</th>
                </tr>
              </thead>
              <tbody>
                {state.data.content.map((entry) => (
                  <tr key={entry.auditId}>
                    <td>#{entry.auditId}</td>
                    <td>{formatUtcDateTime(entry.occurredAt)}</td>
                    <td>
                      {entry.actor}{' '}
                      <Badge tone={AUDIT_ACTOR_KIND_TONES[entry.actorKind]}>
                        {AUDIT_ACTOR_KIND_LABELS[entry.actorKind]}
                      </Badge>
                    </td>
                    <td>
                      <Badge tone={AUDIT_ACTION_TONES[entry.action]}>
                        {AUDIT_ACTION_LABELS[entry.action]}
                      </Badge>
                    </td>
                    <td>
                      {entry.scenario ? (
                        <>
                          {scenarioLabel(entry.scenario)} <code>{entry.scenario}</code>
                        </>
                      ) : (
                        '—'
                      )}
                    </td>
                    <td>
                      <AuditResultLinks resultIds={entry.resultIds} />
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <Pagination
            page={state.data.page}
            size={state.data.size}
            totalElements={state.data.totalElements}
            totalPages={state.data.totalPages}
            onPageChange={setPage}
          />
        </>
      )}

      <p className="page-note page-note--technical">
        Связанный endpoint: <code>GET /management/api/audit</code>
      </p>
    </section>
  )
}
