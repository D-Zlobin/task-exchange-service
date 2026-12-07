CREATE TABLE owner_account (
    id            bigint GENERATED ALWAYS AS IDENTITY,
    login         varchar(64)  NOT NULL,
    password_hash varchar(128) NOT NULL,
    display_name  varchar(128) NOT NULL,
    active        boolean      NOT NULL,
    created_at    timestamptz  NOT NULL,
    CONSTRAINT owner_account_pkey PRIMARY KEY (id),
    CONSTRAINT owner_account_login_uq UNIQUE (login)
);

CREATE TABLE external_task (
    id                      bigint GENERATED ALWAYS AS IDENTITY,
    business_task_id        uuid          NOT NULL,
    title                   varchar(255)  NOT NULL,
    description             varchar(4000) NOT NULL,
    created_at              timestamptz   NOT NULL,
    status                  varchar(32)   NOT NULL,
    temporary_failure_count integer       NOT NULL DEFAULT 0,
    latest_result_seq       bigint,
    CONSTRAINT external_task_pkey PRIMARY KEY (id),
    CONSTRAINT external_task_business_task_id_uq UNIQUE (business_task_id),
    CONSTRAINT external_task_status_chk CHECK (status IN ('NOT_ACCEPTED', 'ACCEPTED', 'REJECTED_CONTENT', 'EXECUTION_SUCCEEDED', 'EXECUTION_FAILED')),
    CONSTRAINT external_task_title_chk CHECK (char_length(title) BETWEEN 1 AND 255),
    CONSTRAINT external_task_description_chk CHECK (char_length(description) BETWEEN 1 AND 4000),
    CONSTRAINT external_task_temporary_failure_count_chk CHECK (temporary_failure_count >= 0)
);

CREATE TABLE incoming_operation (
    id                 bigint GENERATED ALWAYS AS IDENTITY,
    operation_id       uuid          NOT NULL,
    task_id            bigint        NOT NULL,
    received_at        timestamptz   NOT NULL,
    outcome            varchar(32)   NOT NULL,
    error_code         varchar(64),
    error_message      varchar(1024),
    sync_response_lost boolean       NOT NULL DEFAULT FALSE,
    active_preset      varchar(32)   NOT NULL,
    request_payload    jsonb,
    correlation_id     uuid,
    CONSTRAINT incoming_operation_pkey PRIMARY KEY (id),
    CONSTRAINT incoming_operation_operation_id_uq UNIQUE (operation_id),
    CONSTRAINT incoming_operation_task_fk FOREIGN KEY (task_id) REFERENCES external_task (id),
    CONSTRAINT incoming_operation_outcome_chk CHECK (outcome IN ('ACCEPTED', 'TEMPORARY_ERROR', 'PERMANENT_REJECTION')),
    CONSTRAINT incoming_operation_active_preset_chk CHECK (active_preset IN ('NORMAL', 'UNAVAILABLE', 'THREE_TEMPORARY_FAILURES', 'LOST_RESPONSE_AFTER_EXECUTION', 'PERMANENT_CONTENT_REJECTION', 'EXECUTION_FAILURE', 'DELAYED_RESULT_10S', 'MANUAL_RESULT_DELIVERY')),
    CONSTRAINT incoming_operation_error_code_chk CHECK (outcome = 'ACCEPTED' OR error_code IS NOT NULL)
);

CREATE TABLE execution (
    id                   bigint GENERATED ALWAYS AS IDENTITY,
    task_id              bigint      NOT NULL,
    trigger_operation_id bigint      NOT NULL,
    started_at           timestamptz NOT NULL,
    completed_at         timestamptz NOT NULL,
    outcome              varchar(16) NOT NULL,
    failure_reason       text,
    CONSTRAINT execution_pkey PRIMARY KEY (id),
    CONSTRAINT execution_task_id_uq UNIQUE (task_id),
    CONSTRAINT execution_task_fk FOREIGN KEY (task_id) REFERENCES external_task (id),
    CONSTRAINT execution_trigger_operation_fk FOREIGN KEY (trigger_operation_id) REFERENCES incoming_operation (id),
    CONSTRAINT execution_outcome_chk CHECK (outcome IN ('SUCCESS', 'FAILURE')),
    CONSTRAINT execution_completed_at_chk CHECK (completed_at >= started_at),
    CONSTRAINT execution_failure_reason_chk CHECK (outcome = 'SUCCESS' OR failure_reason IS NOT NULL)
);

CREATE INDEX external_task_status_idx ON external_task (status);
CREATE INDEX external_task_created_at_idx ON external_task (created_at DESC);
CREATE INDEX external_task_latest_result_seq_idx ON external_task (latest_result_seq);
CREATE INDEX incoming_operation_task_received_idx ON incoming_operation (task_id, received_at);
CREATE INDEX incoming_operation_received_at_idx ON incoming_operation (received_at DESC);
CREATE INDEX incoming_operation_outcome_received_idx ON incoming_operation (outcome, received_at);
CREATE INDEX execution_completed_at_idx ON execution (completed_at DESC);
