import type { Role } from './auth-api'

export interface NavItem {
  to: string
  label: string
  roles: readonly Role[]
}

/**
 * Пункты меню по ролям из контракта. Инициатор не видит операторские разделы,
 * входящие ошибки и внешний сервис; оператор не видит создание задания;
 * руководитель видит только чтение и не получает изменяющие действия.
 * Скрытие пункта — удобство, а не авторизация: сервер проверяет права сам.
 */
export const NAV_ITEMS: NavItem[] = [
  { to: '/tasks', label: 'Реестр заданий', roles: ['INITIATOR', 'OPERATOR', 'MANAGER'] },
  { to: '/tasks/new', label: 'Создать задание', roles: ['INITIATOR'] },
  { to: '/inbound-errors', label: 'Входящие ошибки', roles: ['OPERATOR', 'MANAGER'] },
  { to: '/external-service', label: 'Внешний сервис', roles: ['OPERATOR', 'MANAGER'] },
  { to: '/reports/executions', label: 'Отчёты', roles: ['INITIATOR', 'OPERATOR', 'MANAGER'] },
]

export function navItemsForRole(role: Role): NavItem[] {
  return NAV_ITEMS.filter((item) => item.roles.includes(role))
}
