-- WP-01-03: очередь доставки, операции доставки, входящие результаты и сверка основной БД.
-- Сущности: docs/contracts/main-db.md §3.4 (delivery_queue), §3.5 (manual_closures),
-- §3.8 (delivery_operations), §3.9 (received_results), §3.12–§3.14 (reconciliation_runs,
-- reconciliation_cursor, reconciliation_findings); указатель tasks.latest_received_result_id — §3.3, §7.
-- История заданий, входящие ошибки и ключи действий — в пакете WP-01-04 (V3).

-- Сохранённая очередь и состояние обмена (1:1 к tasks). Одна активная запись на задание;
-- запись переживает перезапуски, счётчик попыток не сбрасывается и не ограничен сверху.
CREATE TABLE delivery_queue (
    business_task_id uuid        NOT NULL,
    exchange_state   text        NOT NULL,
    next_attempt_at  timestamptz,
    attempt_count    integer     NOT NULL,
    last_error_class text,
    last_error_at    timestamptz,
    updated_at       timestamptz NOT NULL,

    CONSTRAINT delivery_queue_pkey PRIMARY KEY (business_task_id),
    CONSTRAINT delivery_queue_task_fkey FOREIGN KEY (business_task_id) REFERENCES tasks (business_task_id),
    CONSTRAINT delivery_queue_exchange_state_check CHECK (exchange_state IN (
        'PENDING_SEND', 'PENDING_RETRY', 'PENDING_RESULT',
        'ACTION_REQUIRED', 'MANUALLY_CLOSED', 'PROCESSING_COMPLETED')),
    CONSTRAINT delivery_queue_attempt_count_check CHECK (attempt_count >= 0),
    CONSTRAINT delivery_queue_last_error_class_check
        CHECK (last_error_class IS NULL OR last_error_class IN ('TEMPORARY', 'PERMANENT_CONTENT')),
    CONSTRAINT delivery_queue_manually_closed_check
        CHECK (exchange_state <> 'MANUALLY_CLOSED' OR next_attempt_at IS NULL)
);

-- Планировщик и реестр оператора: активные состояния обмена (main-db §8).
CREATE INDEX delivery_queue_exchange_state_idx ON delivery_queue (exchange_state)
    WHERE exchange_state IN ('PENDING_SEND', 'PENDING_RETRY', 'PENDING_RESULT', 'ACTION_REQUIRED');

-- Планировщик: предикат next_attempt_at <= now() по запланированным отправкам и повторам (main-db §8).
CREATE INDEX delivery_queue_next_attempt_at_idx ON delivery_queue (next_attempt_at)
    WHERE next_attempt_at IS NOT NULL AND exchange_state IN ('PENDING_SEND', 'PENDING_RETRY');

-- Ручное закрытие (0..1 к tasks): первая причина, автор и время не переписываются;
-- повторная вставка невозможна благодаря PRIMARY KEY.
CREATE TABLE manual_closures (
    business_task_id uuid        NOT NULL,
    reason           text        NOT NULL,
    reason_norm      text        NOT NULL,
    closed_by        uuid        NOT NULL,
    closed_at        timestamptz NOT NULL,

    CONSTRAINT manual_closures_pkey PRIMARY KEY (business_task_id),
    CONSTRAINT manual_closures_task_fkey FOREIGN KEY (business_task_id) REFERENCES tasks (business_task_id),
    CONSTRAINT manual_closures_operator_fkey FOREIGN KEY (closed_by) REFERENCES users (id)
);

-- Журнал физических отправок: новый operation_id на каждую отправку, стабильный
-- business_task_id между отправками; записи только добавляются, не редактируются.
CREATE TABLE delivery_operations (
    operation_id     uuid        NOT NULL,
    business_task_id uuid        NOT NULL,
    attempt_no       integer     NOT NULL,
    trigger          text        NOT NULL,
    operator_id      uuid,
    sent_at          timestamptz NOT NULL,
    request_payload  jsonb       NOT NULL,
    response_status  varchar(32),
    response_payload jsonb,
    error_class      text,
    error_detail     text,
    duration_ms      integer,
    correlation_id   uuid        NOT NULL,

    CONSTRAINT delivery_operations_pkey PRIMARY KEY (operation_id),
    CONSTRAINT delivery_operations_task_fkey FOREIGN KEY (business_task_id) REFERENCES tasks (business_task_id),
    CONSTRAINT delivery_operations_operator_fkey FOREIGN KEY (operator_id) REFERENCES users (id),
    CONSTRAINT delivery_operations_trigger_check CHECK (trigger IN ('SCHEDULER', 'MANUAL_RETRY')),
    CONSTRAINT delivery_operations_manual_retry_operator_check
        CHECK ((trigger = 'MANUAL_RETRY') = (operator_id IS NOT NULL)),
    CONSTRAINT delivery_operations_error_class_check CHECK (error_class IS NULL OR error_class IN (
        'TEMPORARY_UNAVAILABLE', 'TIMEOUT', 'LOST_RESPONSE',
        'TEMPORARY_REJECT', 'PERMANENT_CONTENT_REJECT', 'UNPARSEABLE_RESPONSE')),
    CONSTRAINT delivery_operations_task_attempt_key UNIQUE (business_task_id, attempt_no)
);

-- Трассировка по correlation ID (main-db §8); неуникальный.
-- Журнал операций задания покрывается UNIQUE (business_task_id, attempt_no).
CREATE INDEX delivery_operations_correlation_id_idx ON delivery_operations (correlation_id);

-- Запуски сверки: запись вставляется в начале запуска (RUNNING) и один раз дополняется
-- итогом; история запусков не редактируется.
CREATE TABLE reconciliation_runs (
    run_id          uuid        NOT NULL,
    mode            text        NOT NULL,
    operator_id     uuid,
    started_at      timestamptz NOT NULL,
    finished_at     timestamptz,
    status          text        NOT NULL,
    cursor_before   bigint      NOT NULL,
    cursor_after    bigint      NOT NULL,
    new_cursor      bigint,
    fetched_count   integer     NOT NULL,
    inserted_count  integer     NOT NULL,
    duplicate_count integer     NOT NULL,
    finding_count   integer     NOT NULL,
    error_message   text,

    CONSTRAINT reconciliation_runs_pkey PRIMARY KEY (run_id),
    CONSTRAINT reconciliation_runs_operator_fkey FOREIGN KEY (operator_id) REFERENCES users (id),
    CONSTRAINT reconciliation_runs_mode_check CHECK (mode IN ('SCHEDULED', 'MANUAL')),
    CONSTRAINT reconciliation_runs_status_check CHECK (status IN ('RUNNING', 'COMPLETED', 'FAILED')),
    CONSTRAINT reconciliation_runs_manual_operator_check
        CHECK ((mode = 'MANUAL') = (operator_id IS NOT NULL)),
    CONSTRAINT reconciliation_runs_finished_check
        CHECK ((status = 'RUNNING') <> (finished_at IS NOT NULL))
);

-- Экран сверки: последние запуски (main-db §8).
CREATE INDEX reconciliation_runs_started_at_idx ON reconciliation_runs (started_at);

-- Курсор сверки: строго одна строка; её блокировка сериализует параллельные запуски.
CREATE TABLE reconciliation_cursor (
    id                smallint    NOT NULL,
    last_external_seq bigint      NOT NULL,
    updated_at        timestamptz NOT NULL,

    CONSTRAINT reconciliation_cursor_pkey PRIMARY KEY (id),
    CONSTRAINT reconciliation_cursor_singleton_check CHECK (id = 1)
);

-- Монотонный внутренний порядок получения результатов назначает сама БД.
CREATE SEQUENCE received_results_receive_sequence_seq;

-- Все входящие результаты (callback и сверка). Каждое фактическое получение сохраняется
-- отдельной записью: дубли result_id и пересечение каналов допустимы, журнал не
-- дедуплицируется. operation_id — логическая связь с delivery_operations, не FK.
CREATE TABLE received_results (
    id                    bigint GENERATED ALWAYS AS IDENTITY,
    result_id             uuid        NOT NULL,
    business_task_id      uuid        NOT NULL,
    operation_id          uuid,
    result_origin         text        NOT NULL,
    external_seq          bigint      NOT NULL,
    outcome               text        NOT NULL,
    payload               jsonb,
    error_message         text,
    occurred_at           timestamptz NOT NULL,
    received_at           timestamptz NOT NULL,
    receive_sequence      bigint      NOT NULL DEFAULT nextval('received_results_receive_sequence_seq'),
    source                text        NOT NULL,
    correlation_id        uuid,
    reconciliation_run_id uuid,

    CONSTRAINT received_results_pkey PRIMARY KEY (id),
    CONSTRAINT received_results_task_fkey FOREIGN KEY (business_task_id) REFERENCES tasks (business_task_id),
    CONSTRAINT received_results_run_fkey FOREIGN KEY (reconciliation_run_id) REFERENCES reconciliation_runs (run_id),
    CONSTRAINT received_results_origin_check CHECK (result_origin IN ('EXECUTION', 'CORRECTED')),
    CONSTRAINT received_results_outcome_check CHECK (outcome IN ('SUCCESS', 'FAILURE')),
    CONSTRAINT received_results_source_check CHECK (source IN ('CALLBACK', 'RECONCILIATION')),
    CONSTRAINT received_results_corrected_operation_check
        CHECK (result_origin = 'EXECUTION' OR operation_id IS NULL),
    CONSTRAINT received_results_reconciliation_source_check
        CHECK ((source = 'RECONCILIATION') = (reconciliation_run_id IS NOT NULL)),
    CONSTRAINT received_results_success_payload_check CHECK (
        (outcome = 'SUCCESS' AND payload IS NOT NULL AND error_message IS NULL)
        OR (outcome = 'FAILURE' AND error_message IS NOT NULL
            AND char_length(error_message) BETWEEN 1 AND 4000 AND payload IS NULL)),
    CONSTRAINT received_results_receive_sequence_key UNIQUE (receive_sequence),
    CONSTRAINT received_results_task_receive_sequence_key UNIQUE (business_task_id, receive_sequence)
);

-- Хронология результатов задания в порядке получения, включая дубли (main-db §8):
-- покрывается UNIQUE (business_task_id, receive_sequence).
-- Дубли result_id: распознавание повторов для статистики сверки и хронология дублей (main-db §8).
CREATE INDEX received_results_result_id_idx ON received_results (result_id);
CREATE INDEX received_results_task_result_occurred_idx
    ON received_results (business_task_id, result_id, occurred_at);

-- Отчёт исполненных: периодный фильтр по received_at успешных результатов (main-db §8).
CREATE INDEX received_results_received_at_idx ON received_results (received_at)
    WHERE outcome = 'SUCCESS';

-- Расхождения сверки и их разрешение оператором; допустимы только вставка и OPEN -> RESOLVED.
CREATE TABLE reconciliation_findings (
    id               bigint GENERATED ALWAYS AS IDENTITY,
    run_id           uuid        NOT NULL,
    type             text        NOT NULL,
    business_task_id uuid,
    result_id        uuid,
    external_seq     bigint,
    detail           text        NOT NULL,
    status           text        NOT NULL,
    resolved_by      uuid,
    resolved_at      timestamptz,

    CONSTRAINT reconciliation_findings_pkey PRIMARY KEY (id),
    CONSTRAINT reconciliation_findings_run_fkey FOREIGN KEY (run_id) REFERENCES reconciliation_runs (run_id),
    CONSTRAINT reconciliation_findings_resolver_fkey FOREIGN KEY (resolved_by) REFERENCES users (id),
    CONSTRAINT reconciliation_findings_type_check CHECK (type IN (
        'MISSING_INBOUND_RESULT', 'OUTCOME_MISMATCH', 'EXECUTION_COUNT_MISMATCH')),
    CONSTRAINT reconciliation_findings_status_check CHECK (status IN ('OPEN', 'RESOLVED')),
    CONSTRAINT reconciliation_findings_resolved_check
        CHECK (status = 'OPEN' OR (resolved_by IS NOT NULL AND resolved_at IS NOT NULL))
);

-- Экран сверки: расхождения запуска и фильтр реестра по состоянию (main-db §8).
CREATE INDEX reconciliation_findings_run_id_idx ON reconciliation_findings (run_id);
CREATE INDEX reconciliation_findings_status_idx ON reconciliation_findings (status);

-- Указатель актуального результата задания: запись с максимальным receive_sequence
-- на момент обновления; фактическое исполнение всегда выводится из этой записи (§3.3, §7).
ALTER TABLE tasks
    ADD COLUMN latest_received_result_id bigint,
    ADD CONSTRAINT tasks_latest_received_result_fkey
        FOREIGN KEY (latest_received_result_id) REFERENCES received_results (id);
