import { useEffect, useRef, useState } from 'react'
import { managementApi, type EmulatorStateView, type ScenarioPreset } from '../../api/client'
import { describeError } from '../../components/QueryStateView'
import { Badge } from '../owner-registry/Badge'
import { SCENARIO_PRESETS, scenarioLabel } from './presets'

interface ScenarioSectionProps {
  state: EmulatorStateView
  /** Принять новое серверное состояние, полученное в ответе PUT /management/api/scenario. */
  onApplied: (next: EmulatorStateView) => void
}

const PRESET_RADIO_GROUP = 'scenario-preset'

/**
 * Выбор глобального пресета поведения (WP-03-06). Предлагаются ровно восемь
 * фиксированных пресетов контракта; произвольные параметры и комбинации не
 * задаются. Смена выполняется через PUT /management/api/scenario только после
 * явного подтверждения, активное значение обновляется из ответа эмулятора.
 * Пресет влияет на новые входящие операции и не изменяет прошлые записи.
 */
export function ScenarioSection({ state, onApplied }: ScenarioSectionProps) {
  const active = state.activeScenario
  const [selected, setSelected] = useState<ScenarioPreset>(active)
  const [confirming, setConfirming] = useState(false)
  const [submitting, setSubmitting] = useState(false)
  const [submitError, setSubmitError] = useState<unknown | null>(null)
  const [appliedMessage, setAppliedMessage] = useState<string | null>(null)
  const mountedRef = useRef(true)
  const submittingRef = useRef(false)

  useEffect(() => {
    mountedRef.current = true
    return () => {
      mountedRef.current = false
    }
  }, [])

  const choose = (preset: ScenarioPreset) => {
    setSelected(preset)
    setConfirming(false)
    setSubmitError(null)
    setAppliedMessage(null)
  }

  const requestChange = () => {
    if (selected === active || submittingRef.current) return
    setSubmitError(null)
    setAppliedMessage(null)
    setConfirming(true)
  }

  const confirmChange = async () => {
    if (submittingRef.current || selected === active) return
    submittingRef.current = true
    setSubmitting(true)
    setSubmitError(null)
    try {
      const next = await managementApi.setScenario(selected)
      if (!mountedRef.current) return
      setConfirming(false)
      setSelected(next.activeScenario)
      setAppliedMessage(
        `Пресет «${scenarioLabel(next.activeScenario)}» применён. Активное значение обновлено из ответа эмулятора и действует для новых входящих операций.`,
      )
      onApplied(next)
    } catch (error: unknown) {
      if (mountedRef.current) setSubmitError(error)
    } finally {
      submittingRef.current = false
      if (mountedRef.current) setSubmitting(false)
    }
  }

  const cancelConfirm = () => {
    if (submittingRef.current) return
    setConfirming(false)
    setSubmitError(null)
  }

  const changeDisabled = selected === active || submitting

  return (
    <section aria-labelledby="scenario-section-heading">
      <h2 id="scenario-section-heading">Глобальный пресет поведения</h2>
      <p className="page-note">
        Пресет применяется глобально ко всем новым входящим операциям эмулятора и сохраняется
        между перезапусками. Смена пресета не изменяет прошлые операции, исполнения и результаты
        и не отменяет уже запланированные события. Консоль владельца остаётся доступной при любом
        пресете, включая UNAVAILABLE. Доступны только восемь фиксированных пресетов; произвольные
        параметры и комбинации не задаются.
      </p>
      <p>
        Сейчас активен: <Badge tone="info">{active}</Badge> «{scenarioLabel(active)}»
      </p>
      <fieldset>
        <legend>Фиксированные пресеты (активен ровно один)</legend>
        {SCENARIO_PRESETS.map((preset) => (
          <div key={preset.value}>
            <label>
              <input
                type="radio"
                name={PRESET_RADIO_GROUP}
                value={preset.value}
                checked={selected === preset.value}
                onChange={() => choose(preset.value)}
                disabled={submitting}
              />{' '}
              <strong>«{preset.label}»</strong> <code>{preset.value}</code>
            </label>
            <p className="page-note">{preset.description}</p>
          </div>
        ))}
      </fieldset>
      <p>
        <button type="button" className="button" onClick={requestChange} disabled={changeDisabled}>
          Изменить пресет
        </button>
      </p>
      {confirming && (
        <div role="alertdialog" aria-label="Подтверждение смены глобального пресета" className="state-block">
          <p>
            Подтвердите смену глобального пресета: сейчас активен «{scenarioLabel(active)}»{' '}
            <code>{active}</code>, будет выбран «{scenarioLabel(selected)}» <code>{selected}</code>.
          </p>
          <p>
            Новый пресет повлияет только на новые входящие операции. Уже записанные операции,
            исполнения и результаты останутся без изменений; уже запланированные события не будут
            отменены.
          </p>
          {submitting && (
            <p className="state-block state-block--empty" role="status">
              Применение пресета…
            </p>
          )}
          {submitError !== null && (
            <p className="form-error" role="alert">
              {describeError(submitError)}
            </p>
          )}
          <p>
            <button type="button" className="button" onClick={() => void confirmChange()} disabled={submitting}>
              Подтвердить смену пресета
            </button>{' '}
            <button type="button" className="button" onClick={cancelConfirm} disabled={submitting}>
              Отмена
            </button>
          </p>
        </div>
      )}
      {appliedMessage !== null && !confirming && (
        <p className="state-block" role="status">
          {appliedMessage}
        </p>
      )}
    </section>
  )
}
