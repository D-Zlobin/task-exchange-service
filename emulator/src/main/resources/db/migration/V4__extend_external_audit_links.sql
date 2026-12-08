-- WP-04-05: ссылки внешнего аудита для фактической доставки результата.
--
-- Ограничения V2 запрещали RESULT_DELIVERED ссылки на результат и команду
-- доставки, поэтому автоматическая доставка фиксировала связь только в details.
-- Единый обработчик аудита (management/audit) записывает RESULT_DELIVERED
-- (actor SYSTEM) со ссылками result_seq и delivery_command_id; инварианты
-- остальных действий не меняются:
--   SCENARIO_CHANGED          — без ссылок, обязателен preset_to;
--   CORRECTED_RESULT_CREATED  — обязательна ссылка на результат, без команды;
--   RESULTS_RELEASED          — обязательна ссылка на команду, без результата.
--
-- Ограничения заменяются как NOT VALID: записи RESULT_DELIVERED, созданные до
-- этой миграции, сохраняются без ссылок (аудит задним числом не
-- переписывается), а все новые записи проверяются полностью.
ALTER TABLE external_audit DROP CONSTRAINT external_audit_result_ref_chk;
ALTER TABLE external_audit DROP CONSTRAINT external_audit_command_ref_chk;

ALTER TABLE external_audit ADD CONSTRAINT external_audit_result_ref_chk CHECK (
    (action IN ('CORRECTED_RESULT_CREATED', 'RESULT_DELIVERED') AND result_seq IS NOT NULL)
    OR (action NOT IN ('CORRECTED_RESULT_CREATED', 'RESULT_DELIVERED') AND result_seq IS NULL)) NOT VALID;

ALTER TABLE external_audit ADD CONSTRAINT external_audit_command_ref_chk CHECK (
    (action IN ('RESULTS_RELEASED', 'RESULT_DELIVERED') AND delivery_command_id IS NOT NULL)
    OR (action NOT IN ('RESULTS_RELEASED', 'RESULT_DELIVERED') AND delivery_command_id IS NULL)) NOT VALID;
