import { useEffect, useRef, useState, type FormEvent } from 'react'
import {
  isAbortError,
  managementApi,
  ManagementNetworkError,
  type CreatedResultView,
  type CreateCorrectedResultInput,
  type ExternalTaskDetail,
  type ResultOutcome,
  type ScenarioPreset,
} from '../../api/client'
import { describeError, ErrorBlock, LoadingBlock } from '../../components/QueryStateView'
import { useManagementQuery } from '../../hooks/useManagementQuery'
import { Badge } from '../owner-registry/Badge'
import { formatUtcDateTime } from '../owner-registry/format'
import {
  EXECUTION_OUTCOME_LABELS,
  EXECUTION_OUTCOME_TONES,
  TASK_STATUS_LABELS,
  TASK_STATUS_TONES,
} from '../owner-registry/labels'
import { RESULT_OUTCOME_LABELS } from '../result-release/labels'
import { correctedDeliveryNote } from './delivery-note'
import { createCorrectedResultIdempotencyKey } from './idempotency'
import { normalizeOccurredAtUtc } from './occurred-at'
import { parsePayloadObject } from './payload'

const ERROR_MESSAGE_MAX_LENGTH = 4000

interface CorrectedResultSectionProps {
  /** Начальный businessTaskId (например, из фильтра журнала результатов на момент открытия страницы). */
  initialBusinessTaskId?: string
  /** Добавить созданный resultId в очередь ручной доставки (WP-03-08). */
  onAddToReleaseQueue: (resultId: string) => void
  /** Перечитать журнал результатов после подтверждённого создания. */
  onCreated: () => void
}

/**
 * Создание исправленного результата владельцем (WP-04-13) для внешнего задания
 * с завершённым успешным или неуспешным бизнес-исполнением. До завершённого
 * исполнения действие недоступно с объяснением; основной остаётся серверная
 * проверка (HTTP 409). Каждая новая команда получает новый криптографически
 * случайный Idempotency-Key; повтор той же незавершённой команды (двойной клик
 * или неопределённый сетевой исход) использует прежний ключ и не создаёт второй
 * результат; после определённого успеха следующая намеренная команда получает
 * новый ключ. Создание — новая запись: прежние результаты, журнал исполнений и
 * счётчик бизнес-исполнений не изменяются.
 */
export function CorrectedResultSection({
  initialBusinessTaskId = '',
  onAddToReleaseQueue,
  onCreated,
}: CorrectedResultSectionProps) {
  const [taskDraft, setTaskDraft] = useState(initialBusinessTaskId)
  const [appliedTaskId, setAppliedTaskId] = useState<string | null>(() => {
    const initial = initialBusinessTaskId.trim()
    return initial === '' ? null : initial
  })

  function applyTask(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const next = taskDraft.trim()
    setAppliedTaskId(next === '' ? null : next)
  }

  return (
    <section aria-labelledby="corrected-result-heading">
      <h2 id="corrected-result-heading">Создать исправленный результат</h2>
      <p className="page-note">
        Исправленный результат создаётся командой{' '}
        <code>POST /management/api/tasks/{'{businessTaskId}'}/results</code> для задания с завершённым
        успешным или неуспешным бизнес-исполнением: новый исход, payload и явный occurredAt (он может
        быть раньше предыдущего сообщения — так воспроизводится задержанный результат). Это всегда новая
        запись с новым resultId: прежние результаты, операции и журнал исполнений не изменяются, а
        независимый счётчик бизнес-исполнений не увеличивается — фиксируется новое внешнее сообщение, а
        не повторное исполнение. Каждая новая команда получает новый криптографически случайный
        Idempotency-Key; повтор той же незавершённой команды (двойной клик или неопределённый сетевой
        исход) использует прежний ключ и не создаёт второй результат.
      </p>
      <form className="filter-bar" onSubmit={applyTask}>
        <label className="field">
          <span>BusinessTaskId задания для исправления</span>
          <input
            type="text"
            name="correctedResultBusinessTaskId"
            value={taskDraft}
            onChange={(event) => setTaskDraft(event.target.value)}
            placeholder="UUID задания"
          />
        </label>
        <button type="submit" className="button">
          Проверить задание
        </button>
      </form>
      {appliedTaskId === null ? (
        <p className="state-block state-block--empty">
          Укажите businessTaskId внешнего задания и нажмите «Проверить задание»: консоль прочитает его
          карточку и, если бизнес-исполнение завершено, откроет форму создания исправленного результата.
        </p>
      ) : (
        <CorrectedResultForm
          key={appliedTaskId}
          businessTaskId={appliedTaskId}
          onAddToReleaseQueue={onAddToReleaseQueue}
          onCreated={onCreated}
        />
      )}
    </section>
  )
}

interface CorrectedResultFormProps {
  businessTaskId: string
  onAddToReleaseQueue: (resultId: string) => void
  onCreated: () => void
}

interface CreatedSnapshot {
  view: CreatedResultView
  /** Счётчик исполнений, прочитанный до создания, — для явного сравнения после. */
  executionsBefore: number
}

function submitErrorSuffix(error: unknown): string {
  if (error instanceof ManagementNetworkError) {
    return (
      'Исход команды не определён: сервер мог успеть создать результат. Повторная отправка той же ' +
      'команды использует прежний Idempotency-Key и не создаст второй результат; введённые данные сохранены.'
    )
  }
  return 'Введённые данные сохранены; повторная отправка той же команды использует прежний Idempotency-Key.'
}

function CorrectedResultForm({ businessTaskId, onAddToReleaseQueue, onCreated }: CorrectedResultFormProps) {
  const taskQuery = useManagementQuery(() => managementApi.getTask(businessTaskId), [businessTaskId])
  const [task, setTask] = useState<ExternalTaskDetail | null>(null)
  const [stateReload, setStateReload] = useState(0)
  const stateQuery = useManagementQuery(() => managementApi.getState(), [stateReload])
  const [preset, setPreset] = useState<ScenarioPreset | null>(null)

  const [outcome, setOutcome] = useState<ResultOutcome>('SUCCESS')
  const [payloadText, setPayloadText] = useState('')
  const [errorMessage, setErrorMessage] = useState('')
  const [occurredAtLocal, setOccurredAtLocal] = useState('')
  const [validationErrors, setValidationErrors] = useState<string[]>([])
  const [submitError, setSubmitError] = useState<unknown | null>(null)
  const [submitting, setSubmitting] = useState(false)
  const [created, setCreated] = useState<CreatedSnapshot | null>(null)

  const mountedRef = useRef(true)
  const submittingRef = useRef(false)
  const abortRef = useRef<AbortController | null>(null)
  /** Незавершённая команда: ключ + точный снимок тела, для которого он выдан. */
  const pendingCommandRef = useRef<{ key: string; fingerprint: string } | null>(null)

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
      abortRef.current?.abort()
    }
  }, [])

  // Последняя успешно прочитанная карточка сохраняется: фоновое перечитывание
  // после создания не размонтирует форму и не теряет введённые данные.
  useEffect(() => {
    if (taskQuery.state.status === 'success') {
      setTask(taskQuery.state.data)
    }
  }, [taskQuery.state])

  useEffect(() => {
    if (stateQuery.state.status === 'success') {
      setPreset(stateQuery.state.data.activeScenario)
    }
  }, [stateQuery.state])

  if (task === null) {
    if (taskQuery.state.status === 'error') {
      return <ErrorBlock error={taskQuery.state.error} onRetry={taskQuery.reload} />
    }
    return <LoadingBlock label="Чтение карточки задания…" />
  }

  const execution = task.execution
  if (execution === null) {
    return (
      <div className="state-block">
        <p>
          Создание исправленного результата пока недоступно: бизнес-исполнение задания ещё не завершено
          (состояние приёма: <Badge tone={TASK_STATUS_TONES[task.status]}>{TASK_STATUS_LABELS[task.status]}</Badge>,
          входящих операций: {task.operationsTotal}, фактических исполнений: {task.executionsTotal}).
        </p>
        <p>
          Исправленный результат допускается только после завершённого успешного или неуспешного
          исполнения. Это ограничение проверяет сервер (отклоняет команду с HTTP 409) — серверная
          проверка основная, а консоль лишь сообщает о ней заранее и не отправляет заведомо отклоняемую
          команду.
        </p>
      </div>
    )
  }

  const submit = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault()
    if (submittingRef.current) return
    const occurredAt = normalizeOccurredAtUtc(occurredAtLocal)
    const errors: string[] = []
    let body: CreateCorrectedResultInput | null = null
    if (outcome === 'SUCCESS') {
      const parsed = parsePayloadObject(payloadText)
      if (!parsed.ok) {
        errors.push(parsed.message)
      } else if (occurredAt.ok) {
        body = { outcome: 'SUCCESS', payload: parsed.value, occurredAt: occurredAt.value }
      }
    } else {
      const trimmed = errorMessage.trim()
      if (trimmed === '') {
        errors.push('errorMessage обязателен для результата с ошибкой исполнения')
      } else if (trimmed.length > ERROR_MESSAGE_MAX_LENGTH) {
        errors.push(`errorMessage не длиннее ${ERROR_MESSAGE_MAX_LENGTH} символов`)
      } else if (occurredAt.ok) {
        body = { outcome: 'FAILURE', errorMessage: trimmed, occurredAt: occurredAt.value }
      }
    }
    if (!occurredAt.ok) {
      errors.push(occurredAt.message)
    }
    if (body === null || errors.length > 0) {
      setValidationErrors(errors.length > 0 ? errors : ['Проверьте поля команды'])
      return
    }
    const fingerprint = JSON.stringify({ businessTaskId, ...body })
    let command = pendingCommandRef.current
    if (command === null || command.fingerprint !== fingerprint) {
      command = { key: createCorrectedResultIdempotencyKey(), fingerprint }
      pendingCommandRef.current = command
    }
    submittingRef.current = true
    setSubmitting(true)
    setValidationErrors([])
    setSubmitError(null)
    const controller = new AbortController()
    abortRef.current = controller
    try {
      const view = await managementApi.createCorrectedResult(businessTaskId, body, command.key, {
        signal: controller.signal,
      })
      if (!mountedRef.current) return
      pendingCommandRef.current = null
      setCreated({ view, executionsBefore: task.executionsTotal })
      setStateReload((count) => count + 1)
      taskQuery.reload()
      onCreated()
    } catch (error: unknown) {
      if (isAbortError(error) || !mountedRef.current) return
      setSubmitError(error)
    } finally {
      submittingRef.current = false
      if (mountedRef.current) setSubmitting(false)
    }
  }

  return (
    <div>
      <p>
        Бизнес-исполнение завершено:{' '}
        <Badge tone={EXECUTION_OUTCOME_TONES[execution.outcome]}>
          {EXECUTION_OUTCOME_LABELS[execution.outcome]}
        </Badge>{' '}
        · наступил {formatUtcDateTime(execution.occurredAt)} · фактических исполнений по заданию:{' '}
        {task.executionsTotal}. Исправленный результат станет новым внешним сообщением по этому заданию.
      </p>
      {preset === 'MANUAL_RESULT_DELIVERY' && (
        <p className="page-note">
          Активен пресет MANUAL_RESULT_DELIVERY: автоматический callback не отправляется — созданный
          результат останется ожидающим (PENDING) до ручной команды доставки (release) в разделе ниже.
        </p>
      )}
      <form onSubmit={(event) => void submit(event)}>
        <fieldset disabled={submitting}>
          <legend>Новый исход и содержимое исправленного результата</legend>
          <p>
            <label>
              <input
                type="radio"
                name="corrected-outcome"
                value="SUCCESS"
                checked={outcome === 'SUCCESS'}
                onChange={() => setOutcome('SUCCESS')}
              />{' '}
              Успех (SUCCESS)
            </label>{' '}
            <label>
              <input
                type="radio"
                name="corrected-outcome"
                value="FAILURE"
                checked={outcome === 'FAILURE'}
                onChange={() => setOutcome('FAILURE')}
              />{' '}
              Ошибка исполнения (FAILURE)
            </label>
          </p>
          {outcome === 'SUCCESS' ? (
            <label className="field">
              <span>Payload успешного результата (JSON-объект)</span>
              <textarea
                name="correctedPayload"
                rows={4}
                value={payloadText}
                onChange={(event) => setPayloadText(event.target.value)}
                placeholder='{"status":"ok"}'
              />
            </label>
          ) : (
            <label className="field">
              <span>
                Понятное сообщение об ошибке исполнения (без stack trace, секретов и внутренних деталей)
              </span>
              <textarea
                name="correctedErrorMessage"
                rows={3}
                value={errorMessage}
                onChange={(event) => setErrorMessage(event.target.value)}
              />
            </label>
          )}
          <label className="field">
            <span>Время наступления исхода occurredAt (UTC)</span>
            <input
              type="datetime-local"
              step={1}
              name="correctedOccurredAt"
              value={occurredAtLocal}
              onChange={(event) => setOccurredAtLocal(event.target.value)}
            />
          </label>
          <p className="page-note">
            Значение передаётся явно как UTC date-time и может быть раньше предыдущего сообщения — так
            воспроизводится задержанный результат.
          </p>
        </fieldset>
        {validationErrors.length > 0 && (
          <div className="form-error" role="alert">
            <p>Команда не отправлена: поля не прошли проверку.</p>
            <ul>
              {validationErrors.map((message) => (
                <li key={message}>{message}</li>
              ))}
            </ul>
          </div>
        )}
        {submitError !== null && (
          <p className="form-error" role="alert">
            {describeError(submitError)} {submitErrorSuffix(submitError)}
          </p>
        )}
        {submitting && (
          <p className="state-block state-block--empty" role="status">
            Создание исправленного результата…
          </p>
        )}
        <p>
          <button type="submit" className="button" disabled={submitting}>
            Создать исправленный результат
          </button>
        </p>
      </form>
      {created !== null && (
        <div className="state-block" role="status">
          <p>
            Исправленный результат создан новой записью: resultId <code>{created.view.resultId}</code>,
            sequence {created.view.sequence}, исход «{RESULT_OUTCOME_LABELS[created.view.outcome]}»,
            наступил {formatUtcDateTime(created.view.occurredAt)}.
          </p>
          <p>
            Прежние записи журнала результатов и журнал исполнений не изменены; повторного
            бизнес-исполнения не было: фактических исполнений по заданию по-прежнему{' '}
            {task.executionsTotal}
            {task.executionsTotal === created.executionsBefore
              ? ` (до создания — ${created.executionsBefore})`
              : ''}
            . Журнал результатов выше перечитан.
          </p>
          <p>{correctedDeliveryNote(preset)}</p>
          <p>
            <button
              type="button"
              className="button"
              onClick={() => onAddToReleaseQueue(created.view.resultId)}
            >
              Добавить resultId в очередь ручной доставки
            </button>{' '}
            Новый результат можно также отметить в таблице журнала. Намеренный повтор того же resultId в
            отдельной команде доставки воспроизводит дубль.
          </p>
        </div>
      )}
    </div>
  )
}
