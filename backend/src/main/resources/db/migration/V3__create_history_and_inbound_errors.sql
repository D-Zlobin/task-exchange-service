-- WP-01-04: входящие ошибки, ключи действий оператора и append-only история основной БД.
-- Сущности: docs/contracts/main-db.md §3.7 (action_keys), §3.10 (inbound_errors),
-- §3.11 (inbound_error_attempts), §3.15 (task_history), §6.6 (reprocess/resolve),
-- индексы §8. Классы ошибок и состояния согласованы с OpenAPI основного приложения
-- (InboundErrorStatus, InboundErrorClass, ResolveInboundErrorRequest).
-- Ссылки на V2 (WP-01-03) — по согласованным именам модели:
-- delivery_operations.operation_id, received_results.id, reconciliation_runs.run_id.

-- Общий реестр входящих ошибок callback. Дубли допустимы: уникальный ключ намеренно
-- отсутствует, каждое сообщение получает свою запись. Идентификаторы из сообщения
-- nullable и внешними ключами не объявляются: класс UNKNOWN_BUSINESS_TASK хранит
-- в том числе неизвестные задания. Связь с заданием возникает только после успешного
-- reprocess (linked_business_task_id).
CREATE TABLE inbound_errors (
    id                      bigint GENERATED ALWAYS AS IDENTITY,
    received_at             timestamptz  NOT NULL,
    business_task_id        uuid,
    operation_id            uuid,
    result_id               uuid,
    error_class             text         NOT NULL,
    diagnostic              text         NOT NULL,
    sanitized_payload       jsonb        NOT NULL,
    auth_passed             boolean      NOT NULL,
    status                  text         NOT NULL,
    linked_business_task_id uuid,
    resolved_by             uuid,
    resolved_at             timestamptz,
    resolve_reason          text,
    resolve_reason_norm     text,

    CONSTRAINT inbound_errors_pkey PRIMARY KEY (id),
    CONSTRAINT inbound_errors_task_fkey
        FOREIGN KEY (linked_business_task_id) REFERENCES tasks (business_task_id),
    CONSTRAINT inbound_errors_resolved_by_fkey
        FOREIGN KEY (resolved_by) REFERENCES users (id),
    CONSTRAINT inbound_errors_error_class_check
        CHECK (error_class IN ('MALFORMED_PAYLOAD', 'UNKNOWN_BUSINESS_TASK', 'UNAUTHENTICATED', 'TEMPORARILY_UNPROCESSABLE')),
    CONSTRAINT inbound_errors_status_check CHECK (status IN ('OPEN', 'RESOLVED')),
    CONSTRAINT inbound_errors_resolved_check
        CHECK (status = 'OPEN'
               OR (resolved_by IS NOT NULL AND resolved_at IS NOT NULL
                   AND resolve_reason IS NOT NULL AND char_length(resolve_reason) BETWEEN 1 AND 1000)),
    CONSTRAINT inbound_errors_resolve_reason_norm_check
        CHECK ((resolve_reason IS NULL) = (resolve_reason_norm IS NULL))
);

-- Реестр входящих ошибок: фильтры по состоянию с хронологией получения, по классу и
-- по всем доступным идентификаторам (main-db §8; частичные индексы nullable-полей).
CREATE INDEX inbound_errors_status_received_at_idx ON inbound_errors (status, received_at);
CREATE INDEX inbound_errors_error_class_idx ON inbound_errors (error_class);
CREATE INDEX inbound_errors_business_task_id_idx ON inbound_errors (business_task_id)
    WHERE business_task_id IS NOT NULL;
CREATE INDEX inbound_errors_operation_id_idx ON inbound_errors (operation_id)
    WHERE operation_id IS NOT NULL;
CREATE INDEX inbound_errors_result_id_idx ON inbound_errors (result_id)
    WHERE result_id IS NOT NULL;

-- Ключи идемпотентности retry / manual-close / reprocess / resolve (domain §4.2).
-- Область уникальности: (actor, action, subject, key) с нормализацией NULL-субъектов
-- к константе (main-db §3.7); CHECK гарантирует ровно один субъект нужного типа.
CREATE TABLE action_keys (
    id               bigint GENERATED ALWAYS AS IDENTITY,
    actor_id         uuid         NOT NULL,
    action           text         NOT NULL,
    subject_task_id  uuid,
    subject_error_id bigint,
    idempotency_key  varchar(255) NOT NULL,
    request_hash     char(64)     NOT NULL,
    result_ref       jsonb,
    created_at       timestamptz  NOT NULL,

    CONSTRAINT action_keys_pkey PRIMARY KEY (id),
    CONSTRAINT action_keys_actor_fkey FOREIGN KEY (actor_id) REFERENCES users (id),
    CONSTRAINT action_keys_subject_task_fkey
        FOREIGN KEY (subject_task_id) REFERENCES tasks (business_task_id),
    CONSTRAINT action_keys_subject_error_fkey
        FOREIGN KEY (subject_error_id) REFERENCES inbound_errors (id),
    CONSTRAINT action_keys_action_check
        CHECK (action IN ('RETRY', 'MANUAL_CLOSE', 'INBOUND_ERROR_REPROCESS', 'INBOUND_ERROR_RESOLVE')),
    CONSTRAINT action_keys_single_subject_check CHECK (
        (action IN ('RETRY', 'MANUAL_CLOSE') AND subject_task_id IS NOT NULL AND subject_error_id IS NULL)
        OR (action IN ('INBOUND_ERROR_REPROCESS', 'INBOUND_ERROR_RESOLVE')
            AND subject_error_id IS NOT NULL AND subject_task_id IS NULL)
    ),
    CONSTRAINT action_keys_key_length_check CHECK (char_length(idempotency_key) BETWEEN 1 AND 255),
    CONSTRAINT action_keys_request_hash_check CHECK (request_hash ~ '^[0-9a-f]{64}$')
);

CREATE UNIQUE INDEX action_keys_actor_action_subject_key_uidx ON action_keys (
    actor_id,
    action,
    COALESCE(subject_task_id, '00000000-0000-0000-0000-000000000000'::uuid),
    COALESCE(subject_error_id, 0::bigint),
    idempotency_key
);

-- Append-only журнал попыток повторной обработки входящих ошибок (main-db §3.11).
CREATE TABLE inbound_error_attempts (
    id               bigint GENERATED ALWAYS AS IDENTITY,
    inbound_error_id bigint      NOT NULL,
    attempt_no       integer     NOT NULL,
    attempted_at     timestamptz NOT NULL,
    actor_id         uuid        NOT NULL,
    action_key_id    bigint,
    outcome          text        NOT NULL,
    diagnostic       text,

    CONSTRAINT inbound_error_attempts_pkey PRIMARY KEY (id),
    CONSTRAINT inbound_error_attempts_error_fkey
        FOREIGN KEY (inbound_error_id) REFERENCES inbound_errors (id),
    CONSTRAINT inbound_error_attempts_actor_fkey FOREIGN KEY (actor_id) REFERENCES users (id),
    CONSTRAINT inbound_error_attempts_action_key_fkey
        FOREIGN KEY (action_key_id) REFERENCES action_keys (id),
    CONSTRAINT inbound_error_attempts_attempt_key UNIQUE (inbound_error_id, attempt_no),
    CONSTRAINT inbound_error_attempts_attempt_no_check CHECK (attempt_no >= 1),
    CONSTRAINT inbound_error_attempts_outcome_check CHECK (outcome IN ('SUCCESS', 'FAILED'))
);

-- Append-only история значимых событий заданий (main-db §3.15): события только
-- добавляются, произвольное редактирование отсутствует (domain §7). Типы событий —
-- внутренний набор модели; пользовательская история API — представление-фильтр.
CREATE TABLE task_history (
    id                 bigint GENERATED ALWAYS AS IDENTITY,
    business_task_id   uuid        NOT NULL,
    event_type         text        NOT NULL,
    occurred_at        timestamptz NOT NULL,
    actor_kind         text        NOT NULL,
    actor_id           uuid,
    reason             text,
    operation_id       uuid,
    received_result_id bigint,
    inbound_error_id   bigint,
    run_id             uuid,
    detail             jsonb,

    CONSTRAINT task_history_pkey PRIMARY KEY (id),
    CONSTRAINT task_history_task_fkey FOREIGN KEY (business_task_id) REFERENCES tasks (business_task_id),
    CONSTRAINT task_history_actor_fkey FOREIGN KEY (actor_id) REFERENCES users (id),
    CONSTRAINT task_history_operation_fkey
        FOREIGN KEY (operation_id) REFERENCES delivery_operations (operation_id),
    CONSTRAINT task_history_result_fkey
        FOREIGN KEY (received_result_id) REFERENCES received_results (id),
    CONSTRAINT task_history_error_fkey
        FOREIGN KEY (inbound_error_id) REFERENCES inbound_errors (id),
    CONSTRAINT task_history_run_fkey FOREIGN KEY (run_id) REFERENCES reconciliation_runs (run_id),
    CONSTRAINT task_history_event_type_check CHECK (event_type IN (
        'TASK_CREATED', 'QUEUED', 'OPERATION_SENT', 'ACCEPTED', 'TEMPORARY_FAILURE',
        'PERMANENT_FAILURE', 'RETRY_REQUESTED', 'MANUALLY_CLOSED', 'RESULT_RECEIVED',
        'RESULT_RECOVERED', 'ERROR_RESOLVED'
    )),
    CONSTRAINT task_history_actor_kind_check CHECK (actor_kind IN ('USER', 'SYSTEM')),
    CONSTRAINT task_history_actor_check CHECK ((actor_kind = 'USER') = (actor_id IS NOT NULL))
);

-- Хронология карточки и пользовательская история: порядок по (business_task_id,
-- occurred_at, id) — стабилен при равных временах событий (main-db §8).
CREATE INDEX task_history_task_occurred_id_idx ON task_history (business_task_id, occurred_at, id);

-- Права на append-only журналы: только SELECT и INSERT; UPDATE/DELETE не выдаются
-- (main-db §3.7, §3.11, §3.15 — фиксируется на уровне миграций шага 1).
-- inbound_errors обновляется только единственным переходом OPEN -> RESOLVED.
REVOKE ALL ON action_keys FROM PUBLIC;
GRANT SELECT, INSERT ON action_keys TO PUBLIC;
REVOKE ALL ON inbound_error_attempts FROM PUBLIC;
GRANT SELECT, INSERT ON inbound_error_attempts TO PUBLIC;
REVOKE ALL ON task_history FROM PUBLIC;
GRANT SELECT, INSERT ON task_history TO PUBLIC;
REVOKE ALL ON inbound_errors FROM PUBLIC;
GRANT SELECT, INSERT, UPDATE ON inbound_errors TO PUBLIC;
-- Суррогатные ключи identity читаются из последовательностей: без USAGE INSERT в
-- журналы не сработает для ролей, отличных от владельца таблиц.
GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO PUBLIC;
