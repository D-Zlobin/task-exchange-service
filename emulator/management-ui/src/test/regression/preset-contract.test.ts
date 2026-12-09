import { describe, expect, it } from 'vitest'
import { SCENARIO_PRESETS, scenarioDescription, scenarioLabel } from '../../features/scenario/presets'
import type { components } from '../../api/schema'

/**
 * S06-WP06-05-03/04. Контрактный регресс фиксированных пресетов консоли
 * (docs/spec/04-emulator-contract.md §«Фиксированные пресеты», П02/П07):
 * консоль предлагает ровно восемь пресетов — не больше и не меньше, в порядке
 * контракта, каждое значение входит в enum ScenarioPreset сгенерированной схемы
 * OpenAPI (docs/contracts/emulator-api.openapi.yaml), а описания дословно
 * совпадают с текстом спецификации. Таблица CONTRACT_PRESETS — точная копия
 * колонки «Точное поведение» спецификации; расхождение текста контракта и UI
 * ловится здесь, а не визуально.
 */

type SchemaPreset = components['schemas']['ScenarioPreset']

const CONTRACT_PRESETS: ReadonlyArray<{ value: SchemaPreset; spec: string }> = [
  {
    value: 'NORMAL',
    spec: 'Задание принимается и успешно исполняется один раз, результат автоматически доставляется без дублей в обычном порядке',
  },
  {
    value: 'UNAVAILABLE',
    spec: 'POST /external-api/tasks возвращает временную ошибку 503, исполнение не начинается; консоль остаётся доступной',
  },
  {
    value: 'THREE_TEMPORARY_FAILURES',
    spec: 'Первые три операции каждого business_task_id получают временную ошибку 503, следующая операция обрабатывается по NORMAL; счётчики сохраняются',
  },
  {
    value: 'LOST_RESPONSE_AFTER_EXECUTION',
    spec: 'Запрос обрабатывается и результат сохраняется, но синхронный ответ не возвращается и основной клиент получает таймаут; повторы имеют новые operation_id, но не повторяют исполнение. Пока пресет активен, callback удерживается, а результат доступен сверке; после выбора NORMAL отложенный callback доставляется автоматически',
  },
  {
    value: 'PERMANENT_CONTENT_REJECTION',
    spec: 'Задание отклоняется с ошибкой валидации 422 до исполнения',
  },
  {
    value: 'EXECUTION_FAILURE',
    spec: 'Задание принимается, одно бизнес-исполнение завершается ошибкой, результат с ошибкой доставляется',
  },
  {
    value: 'DELAYED_RESULT_10S',
    spec: 'Задание успешно исполняется, результат сохраняется сразу и автоматически доставляется через 10 секунд',
  },
  {
    value: 'MANUAL_RESULT_DELIVERY',
    spec: 'Результат сохраняется без callback; владелец выбирает и доставляет result_id вручную в произвольном порядке, включая повтор одного идентификатора',
  },
]

describe('S06-WP06-05-03: ровно восемь пресетов консоли (контракт §фиксированные пресеты, П02/П07)', () => {
  it('консоль предлагает ровно восемь пресетов контракта в его порядке и без лишних значений', () => {
    expect(SCENARIO_PRESETS).toHaveLength(8)
    expect(SCENARIO_PRESETS.map((preset) => preset.value)).toEqual(
      CONTRACT_PRESETS.map((preset) => preset.value),
    )
    // исчерпываемость на уровне типов: Record<ScenarioPreset, ...> в presets.ts
    // не позволяет добавить пресет схемы без записи в консоли — здесь фиксируем
    // обратную сторону: каждое значение консоли является членом enum схемы
    const schemaValues: SchemaPreset[] = [
      'NORMAL',
      'UNAVAILABLE',
      'THREE_TEMPORARY_FAILURES',
      'LOST_RESPONSE_AFTER_EXECUTION',
      'PERMANENT_CONTENT_REJECTION',
      'EXECUTION_FAILURE',
      'DELAYED_RESULT_10S',
      'MANUAL_RESULT_DELIVERY',
    ]
    for (const preset of SCENARIO_PRESETS) {
      expect(schemaValues).toContain(preset.value)
    }
  })

  it('каждый пресет имеет непустое русское название', () => {
    for (const preset of SCENARIO_PRESETS) {
      expect(scenarioLabel(preset.value).length).toBeGreaterThan(0)
    }
  })
})

describe('S06-WP06-05-04: точные описания пресетов из спецификации (контракт §фиксированные пресеты)', () => {
  it.each(CONTRACT_PRESETS.map((preset) => [preset.value, preset.spec] as const))(
    'описание пресета %s дословно совпадает со спецификацией',
    (value, spec) => {
      expect(scenarioDescription(value)).toBe(spec)
    },
  )
})
