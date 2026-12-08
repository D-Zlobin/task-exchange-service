/**
 * Адреса экранов входящих ошибок в основном SPA. Маршруты /inbound-errors и
 * /inbound-errors/:id подключаются в App.tsx координатором и доступны ролям
 * OPERATOR и MANAGER; карточка читает идентификатор из параметров адреса и
 * сама пути не знает.
 */
export const INBOUND_ERROR_LIST_PATH = '/inbound-errors'
export const INBOUND_ERROR_DETAILS_PATH = '/inbound-errors'
