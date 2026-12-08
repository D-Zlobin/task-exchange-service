/**
 * Адреса экранов оператора в основном SPA. Маршруты подключены в App.tsx
 * (WP-03-12) и доступны только роли OPERATOR; карточка читает идентификатор
 * задания из параметров адреса и сама пути не знает.
 */
export const OPERATOR_TASK_LIST_PATH = '/operator/tasks'
export const OPERATOR_PROBLEM_QUEUE_PATH = '/operator/tasks/problem-queue'
export const OPERATOR_TASK_DETAILS_PATH = '/operator/tasks'