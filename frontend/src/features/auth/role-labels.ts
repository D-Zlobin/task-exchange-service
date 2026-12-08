import type { Role } from './auth-api'

export const ROLE_LABELS: Record<Role, string> = {
  INITIATOR: 'Инициатор',
  OPERATOR: 'Оператор интеграции',
  MANAGER: 'Руководитель',
}
