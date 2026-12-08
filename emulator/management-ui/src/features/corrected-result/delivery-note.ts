import type { ScenarioPreset } from '../../api/client'

/**
 * Точное ожидание доставки созданного исправленного результата по активному
 * пресету (docs/spec/04-emulator-contract.md §«Исправленный результат»):
 * в MANUAL_RESULT_DELIVERY явно показывается ожидание ручного release, а для
 * остальных пресетов текст не обещает автоматическую доставку там, где её нет.
 */
export function correctedDeliveryNote(preset: ScenarioPreset | null): string {
  switch (preset) {
    case 'MANUAL_RESULT_DELIVERY':
      return (
        'Активен пресет MANUAL_RESULT_DELIVERY: автоматический callback не отправляется — созданный ' +
        'результат остаётся ожидающим (PENDING) до ручной команды доставки (release) в разделе ниже.'
      )
    case 'LOST_RESPONSE_AFTER_EXECUTION':
      return (
        'Активен пресет LOST_RESPONSE_AFTER_EXECUTION: callback удерживается пресетом (HELD) и будет ' +
        'доставлен автоматически после выбора NORMAL; результат уже доступен сверке.'
      )
    case 'DELAYED_RESULT_10S':
      return (
        'Активен пресет DELAYED_RESULT_10S: автоматическая доставка запланирована примерно через ' +
        '10 секунд (SCHEDULED_DELAY).'
      )
    case null:
      return (
        'Правило доставки определяется активным пресетом эмулятора; фактический статус доставки новой ' +
        'записи смотрите в перечитанном журнале результатов.'
      )
    default:
      return (
        `Активен пресет ${preset}: к созданному результату применяется его обычное правило — ` +
        'автоматическая доставка ближайшим циклом диспетчера эмулятора; пока результат ожидает (PENDING), ' +
        'доступна и явная ручная доставка.'
      )
  }
}
