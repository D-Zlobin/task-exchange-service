import { apiGet } from '../../api/client'
import type { components } from '../../api/schema'

export type Dashboard = components['schemas']['Dashboard']

/**
 * Сводные показатели руководителя. Счётчики и критерий фактического успеха
 * задаёт сервер; клиент только читает согласованные значения и не вычисляет
 * их из реестра самостоятельно.
 */
export function fetchDashboard(): Promise<Dashboard> {
  return apiGet('/api/dashboard')
}
