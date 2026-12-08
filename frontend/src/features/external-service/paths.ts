/**
 * Адреса экранов внешнего сервиса в основном SPA. Маршруты подключены в
 * App.tsx и доступны ролям OPERATOR и MANAGER (обе — только чтение); карточка
 * читает businessTaskId из параметров адреса и сама пути не знает.
 */
export const EXTERNAL_SERVICE_PATH = '/external-service'
export const EXTERNAL_TASK_LIST_PATH = '/external-service/tasks'
export const EXTERNAL_TASK_DETAILS_PATH = '/external-service/tasks'
export const EXTERNAL_OPERATIONS_PATH = '/external-service/operations'
export const EXTERNAL_EXECUTIONS_PATH = '/external-service/executions'
export const EXTERNAL_RESULTS_PATH = '/external-service/results'
export const EXTERNAL_AUDIT_PATH = '/external-service/audit'

/**
 * Внутренняя карточка того же задания для сопоставления внешних
 * operation/result/audit ID с внутренней историей: у оператора это
 * техническая карточка /operator/tasks/{id}, у руководителя — общая
 * read-only карточка /tasks/{id}. Для остальных ролей ссылки нет (раздел им
 * недоступен), null — ссылка не показывается.
 */
export function internalTaskPathForRole(role: string, businessTaskId: string): string | null {
  if (role === 'OPERATOR') {
    return `/operator/tasks/${businessTaskId}`
  }
  if (role === 'MANAGER') {
    return `/tasks/${businessTaskId}`
  }
  return null
}
