-- WP-04-01: публичный идентификатор записи входящей ошибки.
-- OpenAPI основного приложения фиксирует InboundErrorListItem.id как uuid
-- (InboundErrorIdPathParam, формат uuid), а внутренний PK inbound_errors.id —
-- bigint identity: на него опираются action_keys.subject_error_id,
-- inbound_error_attempts.inbound_error_id и task_history.inbound_error_id
-- (docs/contracts/main-db.md §3.7, §3.10, §3.11, §3.15). Миграция добавляет
-- отдельную публичную колонку: API принимает и возвращает только public_id,
-- внутренние ключи и внешние ссылки продолжают использовать bigint.
-- DEFAULT gen_random_uuid() (ядро PostgreSQL 16) назначает значение каждой
-- существующей и каждой новой записи; уникальность закрепляет индекс.

ALTER TABLE inbound_errors
    ADD COLUMN public_id uuid NOT NULL DEFAULT gen_random_uuid();

CREATE UNIQUE INDEX inbound_errors_public_id_uidx ON inbound_errors (public_id);
