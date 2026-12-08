/**
 * Исходящая доставка заданий во внешний эмулятор: сохранённая очередь
 * delivery_queue, планировщик отправок, HTTP-клиент /external-api/tasks и
 * журнал физических попыток delivery_operations. Каждая отправка получает
 * новый operation_id и correlation ID; временные сбои повторяются без лимита
 * с экспоненциальной паузой, постоянные переводят обмен в ACTION_REQUIRED.
 */
package com.secreate.backend.integration.delivery;
