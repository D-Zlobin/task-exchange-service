-- WP-03-10: сохранённый ручной триггер следующей физической отправки.
-- Ручной retry оператора (main-db §6.2) переставляет запись очереди в
-- PENDING_SEND с next_attempt_at = now(); чтобы DeliveryProcessor записал
-- физическую операцию с trigger = 'MANUAL_RETRY' и operator_id автора
-- (main-db §3.8), триггер сохраняется в самой записи очереди и потребляется
-- первой же отправкой в той же транзакции. Последующие автоматические
-- повторы после временного сбоя снова пишутся с trigger = 'SCHEDULER'.

ALTER TABLE delivery_queue
    ADD COLUMN pending_trigger     text,
    ADD COLUMN pending_operator_id uuid;

-- Единственный поддерживаемый отложенный триггер — ручной повтор оператора.
ALTER TABLE delivery_queue
    ADD CONSTRAINT delivery_queue_pending_trigger_check
        CHECK (pending_trigger IS NULL OR pending_trigger = 'MANUAL_RETRY');

-- Триггер и его автор появляются и снимаются только вместе: для SCHEDULER
-- обе колонки NULL (соответствует CHECK журнала операций main-db §3.8).
-- pending_operator_id — логическая связь с users без внешнего ключа, как
-- delivery_operations.operation_id в received_results (main-db §3.9): состав
-- внешних ключей V2 не изменяется.
ALTER TABLE delivery_queue
    ADD CONSTRAINT delivery_queue_pending_trigger_operator_check
        CHECK ((pending_trigger IS NULL) = (pending_operator_id IS NULL));
