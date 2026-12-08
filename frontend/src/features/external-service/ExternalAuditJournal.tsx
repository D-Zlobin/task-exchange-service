import { Link, useSearchParams } from 'react-router-dom'
import { formatUtcAsLocal } from '../../api/datetime'
import {
  fetchExternalAudit,
  type AuditAction,
  type ExternalAuditEntry,
  type ExternalAuditParams,
} from './api'
import { AuditActionBadge } from './badges'
import { ExternalJournalResults } from './ExternalJournalResults'
import { AUDIT_ACTION_LABELS, AUDIT_ACTOR_KIND_LABELS, SCENARIO_PRESET_LABELS } from './labels'
import { AUDIT_ACTIONS, buildExternalAuditSearch, parseExternalAuditParams } from './list-params'
import { EXTERNAL_RESULTS_PATH } from './paths'
import './external-service.css'

interface ExternalAuditFiltersProps {
  params: ExternalAuditParams
  onApply: (patch: Partial<ExternalAuditParams>) => void
}

function ExternalAuditFilters({ params, onApply }: ExternalAuditFiltersProps) {
  return (
    <form className="task-list__filters" onSubmit={(event) => event.preventDefault()}>
      <div className="task-list__field">
        <label htmlFor="external-audit-action">Действие</label>
        <select
          id="external-audit-action"
          name="action"
          value={params.action}
          onChange={(event) =>
            onApply({ action: (event.target.value || '') as AuditAction | '', page: 0 })
          }
        >
          <option value="">Все действия</option>
          {AUDIT_ACTIONS.map((action) => (
            <option key={action} value={action}>
              {AUDIT_ACTION_LABELS[action]}
            </option>
          ))}
        </select>
      </div>
      <div className="task-list__field">
        <label htmlFor="external-audit-sort">Сортировка</label>
        <select
          id="external-audit-sort"
          name="sort"
          value={params.sort}
          onChange={(event) =>
            onApply({ sort: event.target.value as ExternalAuditParams['sort'], page: 0 })
          }
        >
          <option value="occurredAt,desc">Сначала новые</option>
          <option value="occurredAt,asc">Сначала старые</option>
          <option value="auditId,desc">По номеру записи</option>
        </select>
      </div>
    </form>
  )
}

function ExternalAuditItemView({ entry }: { entry: ExternalAuditEntry }) {
  return (
    <>
      <div className="external-journal__item-head">
        <AuditActionBadge action={entry.action} />
        <time className="task-list__item-time">{formatUtcAsLocal(entry.occurredAt)}</time>
      </div>
      <p className="external-journal__line">
        Запись аудита: <span className="external-journal__id">{entry.auditId}</span>
      </p>
      <p className="external-journal__line">
        Автор: {entry.actor} ({AUDIT_ACTOR_KIND_LABELS[entry.actorKind]})
      </p>
      {entry.scenario ? (
        <p className="external-journal__line">
          Новый пресет: {SCENARIO_PRESET_LABELS[entry.scenario]}{' '}
          <span className="external-journal__id">{entry.scenario}</span>
        </p>
      ) : null}
      {entry.resultIds && entry.resultIds.length > 0 ? (
        <p className="external-journal__line">
          Результаты:{' '}
          {entry.resultIds.map((resultId, index) => (
            <span key={resultId}>
              {index > 0 ? ', ' : ''}
              <Link to={EXTERNAL_RESULTS_PATH}>
                <span className="external-journal__id">{resultId}</span>
              </Link>
            </span>
          ))}
        </p>
      ) : null}
    </>
  )
}

/**
 * Внешний аудит действий владельца (GET /api/external-service/audit): смены
 * пресетов, создание исправленных результатов и доставки (ручные USER и
 * автоматические SYSTEM). Журнал append-only и только для чтения; основной
 * backend авторство записей не подменяет. Фильтр по типу действия и
 * сортировка живут в query-строке адреса.
 */
export function ExternalAuditJournal() {
  const [searchParams, setSearchParams] = useSearchParams()
  const params = parseExternalAuditParams(searchParams)

  const applyParams = (patch: Partial<ExternalAuditParams>) => {
    setSearchParams(buildExternalAuditSearch({ ...params, ...patch }), { replace: true })
  }

  return (
    <section className="task-list" aria-label="Внешний аудит">
      <div className="task-list__header">
        <h1>Внешний аудит</h1>
      </div>
      <p className="task-list__meta">
        Действия владельца внешнего сервиса и автоматические доставки результатов с автором и
        временем. audit_id и result_id позволяют сопоставить записи с внутренней историей.
      </p>
      <ExternalAuditFilters params={params} onApply={applyParams} />
      <ExternalJournalResults
        key={searchParams.toString()}
        fetchPage={() => fetchExternalAudit(params)}
        renderItem={(entry) => <ExternalAuditItemView entry={entry} />}
        itemKey={(entry) => String(entry.auditId)}
        listLabel="Внешний аудит"
        loadingLabel="Загрузка аудита…"
        emptyTitle="Записей аудита пока нет"
        emptyDescription="Смены пресетов, создание и доставка результатов появятся в этом журнале."
        hasFilters={params.action !== ''}
        onPageChange={(nextPage) => applyParams({ page: nextPage })}
      />
    </section>
  )
}
