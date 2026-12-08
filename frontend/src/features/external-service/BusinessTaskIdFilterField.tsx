/** Текст ошибки фильтра businessTaskId: принимается только UUID контракта. */
export const BUSINESS_TASK_ID_FILTER_ERROR =
  'Укажите идентификатор задания в формате UUID или оставьте поле пустым.'

/**
 * Общее поле фильтра по businessTaskId журналов внешнего сервиса. Значение
 * читается формой из FormData; ошибка валидации показывается рядом с полем и
 * запрос не отправляется.
 */
export function BusinessTaskIdFilterField({
  id,
  defaultValue,
  error,
}: {
  id: string
  defaultValue: string
  error: string | null
}) {
  return (
    <div className="task-list__field">
      <label htmlFor={id}>Идентификатор задания (UUID)</label>
      <input
        id={id}
        name="businessTaskId"
        defaultValue={defaultValue}
        aria-invalid={error ? true : undefined}
        aria-describedby={error ? `${id}-error` : undefined}
      />
      {error ? (
        <p id={`${id}-error`} className="external-field-error" role="alert">
          {error}
        </p>
      ) : null}
    </div>
  )
}
