import type { ScenarioPreset } from '../../api/client'

export interface ScenarioPresetInfo {
  value: ScenarioPreset
  /** Короткое русское название для списка и сообщений. */
  label: string
  /** Точное описание поведения из docs/spec/04-emulator-contract.md §«Фиксированные пресеты». */
  description: string
}

/**
 * Фиксированный порядок всех восьми пресетов. UI предлагает ровно эти
 * значения и ничего больше: произвольные параметры и комбинации не задаются.
 * Record проверяет исчерпываемость на этапе компиляции: при добавлении
 * пресета в контракт без записи здесь сборка не пройдёт.
 */
const SCENARIO_PRESET_INFO: Record<ScenarioPreset, Omit<ScenarioPresetInfo, 'value'>> = {
  NORMAL: {
    label: 'Обычная работа',
    description:
      'Задание принимается и успешно исполняется один раз, результат автоматически доставляется без дублей в обычном порядке',
  },
  UNAVAILABLE: {
    label: 'Внешнее API недоступно (временная 503)',
    description:
      'POST /external-api/tasks возвращает временную ошибку 503, исполнение не начинается; консоль остаётся доступной',
  },
  THREE_TEMPORARY_FAILURES: {
    label: 'Три временных отказа для каждого задания',
    description:
      'Первые три операции каждого business_task_id получают временную ошибку 503, следующая операция обрабатывается по NORMAL; счётчики сохраняются',
  },
  LOST_RESPONSE_AFTER_EXECUTION: {
    label: 'Потеря синхронного ответа после исполнения',
    description:
      'Запрос обрабатывается и результат сохраняется, но синхронный ответ не возвращается и основной клиент получает таймаут; повторы имеют новые operation_id, но не повторяют исполнение. Пока пресет активен, callback удерживается, а результат доступен сверке; после выбора NORMAL отложенный callback доставляется автоматически',
  },
  PERMANENT_CONTENT_REJECTION: {
    label: 'Постоянное отклонение содержимого (422)',
    description: 'Задание отклоняется с ошибкой валидации 422 до исполнения',
  },
  EXECUTION_FAILURE: {
    label: 'Ошибка бизнес-исполнения',
    description:
      'Задание принимается, одно бизнес-исполнение завершается ошибкой, результат с ошибкой доставляется',
  },
  DELAYED_RESULT_10S: {
    label: 'Результат с задержкой 10 секунд',
    description:
      'Задание успешно исполняется, результат сохраняется сразу и автоматически доставляется через 10 секунд',
  },
  MANUAL_RESULT_DELIVERY: {
    label: 'Ручная доставка результатов владельцем',
    description:
      'Результат сохраняется без callback; владелец выбирает и доставляет result_id вручную в произвольном порядке, включая повтор одного идентификатора',
  },
}

export const SCENARIO_PRESETS: readonly ScenarioPresetInfo[] = (
  Object.keys(SCENARIO_PRESET_INFO) as ScenarioPreset[]
).map((value) => ({ value, ...SCENARIO_PRESET_INFO[value] }))

export function scenarioLabel(preset: ScenarioPreset): string {
  return SCENARIO_PRESET_INFO[preset].label
}

export function scenarioDescription(preset: ScenarioPreset): string {
  return SCENARIO_PRESET_INFO[preset].description
}
