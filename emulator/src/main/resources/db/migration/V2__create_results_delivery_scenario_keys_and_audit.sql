CREATE TABLE result (
    seq                         bigint GENERATED ALWAYS AS IDENTITY,
    result_id                   uuid          NOT NULL,
    task_id                     bigint        NOT NULL,
    origin_operation_id         bigint,
    source                      varchar(16)   NOT NULL,
    outcome                     varchar(16)   NOT NULL,
    payload                     jsonb,
    error_message               varchar(4000),
    occurred_at                 timestamptz   NOT NULL,
    created_at                  timestamptz   NOT NULL,
    created_under_preset        varchar(32)   NOT NULL,
    correlation_id              uuid,
    delivery_mode               varchar(16)   NOT NULL,
    delivery_status             varchar(24)   NOT NULL,
    scheduled_delivery_at       timestamptz,
    created_by_owner_account_id bigint,
    CONSTRAINT result_pkey PRIMARY KEY (seq),
    CONSTRAINT result_result_id_uq UNIQUE (result_id),
    CONSTRAINT result_task_fk FOREIGN KEY (task_id) REFERENCES external_task (id),
    CONSTRAINT result_origin_operation_fk FOREIGN KEY (origin_operation_id) REFERENCES incoming_operation (id),
    CONSTRAINT result_created_by_owner_fk FOREIGN KEY (created_by_owner_account_id) REFERENCES owner_account (id),
    CONSTRAINT result_source_chk CHECK (source IN ('EXECUTION', 'CORRECTED')),
    CONSTRAINT result_source_origin_chk CHECK (source <> 'CORRECTED' OR origin_operation_id IS NULL),
    CONSTRAINT result_source_owner_chk CHECK ((source = 'CORRECTED') = (created_by_owner_account_id IS NOT NULL)),
    CONSTRAINT result_outcome_chk CHECK (outcome IN ('SUCCESS', 'FAILURE')),
    CONSTRAINT result_payload_chk CHECK ((outcome = 'SUCCESS') = (payload IS NOT NULL)),
    CONSTRAINT result_error_message_chk CHECK ((outcome = 'FAILURE') = (error_message IS NOT NULL)),
    CONSTRAINT result_created_under_preset_chk CHECK (created_under_preset IN ('NORMAL', 'UNAVAILABLE', 'THREE_TEMPORARY_FAILURES', 'LOST_RESPONSE_AFTER_EXECUTION', 'PERMANENT_CONTENT_REJECTION', 'EXECUTION_FAILURE', 'DELAYED_RESULT_10S', 'MANUAL_RESULT_DELIVERY')),
    CONSTRAINT result_delivery_mode_chk CHECK (delivery_mode IN ('AUTOMATIC', 'MANUAL')),
    CONSTRAINT result_delivery_status_chk CHECK (delivery_status IN ('PENDING', 'SCHEDULED_DELAY', 'HELD', 'DELIVERED')),
    CONSTRAINT result_scheduled_delivery_at_chk CHECK (scheduled_delivery_at IS NULL OR scheduled_delivery_at >= created_at),
    CONSTRAINT result_scheduled_delay_chk CHECK (delivery_status <> 'SCHEDULED_DELAY' OR scheduled_delivery_at IS NOT NULL)
);

CREATE TABLE delivery_command (
    id                          bigint GENERATED ALWAYS AS IDENTITY,
    kind                        varchar(16) NOT NULL,
    ordered_result_ids          jsonb       NOT NULL,
    created_at                  timestamptz NOT NULL,
    created_by_owner_account_id bigint,
    preset_at_command           varchar(32) NOT NULL,
    CONSTRAINT delivery_command_pkey PRIMARY KEY (id),
    CONSTRAINT delivery_command_kind_chk CHECK (kind IN ('MANUAL', 'AUTOMATIC')),
    CONSTRAINT delivery_command_ordered_result_ids_chk CHECK (jsonb_typeof(ordered_result_ids) = 'array'),
    CONSTRAINT delivery_command_preset_at_command_chk CHECK (preset_at_command IN ('NORMAL', 'UNAVAILABLE', 'THREE_TEMPORARY_FAILURES', 'LOST_RESPONSE_AFTER_EXECUTION', 'PERMANENT_CONTENT_REJECTION', 'EXECUTION_FAILURE', 'DELAYED_RESULT_10S', 'MANUAL_RESULT_DELIVERY')),
    CONSTRAINT delivery_command_created_by_owner_fk FOREIGN KEY (created_by_owner_account_id) REFERENCES owner_account (id),
    CONSTRAINT delivery_command_manual_owner_chk CHECK (kind <> 'MANUAL' OR created_by_owner_account_id IS NOT NULL),
    CONSTRAINT delivery_command_automatic_owner_chk CHECK (kind <> 'AUTOMATIC' OR created_by_owner_account_id IS NULL)
);

CREATE TABLE delivery_attempt (
    id                  bigint GENERATED ALWAYS AS IDENTITY,
    delivery_command_id bigint      NOT NULL,
    position_in_command integer     NOT NULL,
    result_seq          bigint      NOT NULL,
    status              varchar(16) NOT NULL,
    started_at          timestamptz NOT NULL,
    finished_at         timestamptz,
    http_status         integer,
    error_message       varchar(1024),
    correlation_id      uuid,
    CONSTRAINT delivery_attempt_pkey PRIMARY KEY (id),
    CONSTRAINT delivery_attempt_command_position_uq UNIQUE (delivery_command_id, position_in_command),
    CONSTRAINT delivery_attempt_command_fk FOREIGN KEY (delivery_command_id) REFERENCES delivery_command (id),
    CONSTRAINT delivery_attempt_result_fk FOREIGN KEY (result_seq) REFERENCES result (seq),
    CONSTRAINT delivery_attempt_position_chk CHECK (position_in_command >= 0),
    CONSTRAINT delivery_attempt_status_chk CHECK (status IN ('SUCCESS', 'FAILURE')),
    CONSTRAINT delivery_attempt_finished_at_chk CHECK (finished_at IS NULL OR finished_at >= started_at),
    CONSTRAINT delivery_attempt_error_message_chk CHECK (status = 'SUCCESS' OR error_message IS NOT NULL)
);

CREATE TABLE scenario_state (
    id                          smallint    NOT NULL,
    active_preset               varchar(32) NOT NULL,
    updated_at                  timestamptz NOT NULL,
    updated_by_owner_account_id bigint,
    CONSTRAINT scenario_state_pkey PRIMARY KEY (id),
    CONSTRAINT scenario_state_single_row_chk CHECK (id = 1),
    CONSTRAINT scenario_state_active_preset_chk CHECK (active_preset IN ('NORMAL', 'UNAVAILABLE', 'THREE_TEMPORARY_FAILURES', 'LOST_RESPONSE_AFTER_EXECUTION', 'PERMANENT_CONTENT_REJECTION', 'EXECUTION_FAILURE', 'DELAYED_RESULT_10S', 'MANUAL_RESULT_DELIVERY')),
    CONSTRAINT scenario_state_updated_by_owner_fk FOREIGN KEY (updated_by_owner_account_id) REFERENCES owner_account (id)
);

INSERT INTO scenario_state (id, active_preset, updated_at) VALUES (1, 'NORMAL', now());

CREATE TABLE idempotency_key (
    id                 bigint GENERATED ALWAYS AS IDENTITY,
    endpoint           varchar(32)  NOT NULL,
    key                varchar(255) NOT NULL,
    owner_account_id   bigint       NOT NULL,
    request_hash       varchar(128) NOT NULL,
    response_snapshot  jsonb        NOT NULL,
    created_result_seq bigint,
    created_command_id bigint,
    created_at         timestamptz  NOT NULL,
    CONSTRAINT idempotency_key_pkey PRIMARY KEY (id),
    CONSTRAINT idempotency_key_endpoint_owner_key_uq UNIQUE (endpoint, owner_account_id, key),
    CONSTRAINT idempotency_key_endpoint_chk CHECK (endpoint IN ('RESULT_CREATE', 'RESULT_RELEASE')),
    CONSTRAINT idempotency_key_key_chk CHECK (char_length(key) BETWEEN 1 AND 255),
    CONSTRAINT idempotency_key_owner_fk FOREIGN KEY (owner_account_id) REFERENCES owner_account (id),
    CONSTRAINT idempotency_key_created_result_fk FOREIGN KEY (created_result_seq) REFERENCES result (seq),
    CONSTRAINT idempotency_key_created_command_fk FOREIGN KEY (created_command_id) REFERENCES delivery_command (id),
    CONSTRAINT idempotency_key_created_ref_chk CHECK (
        (endpoint = 'RESULT_CREATE' AND created_result_seq IS NOT NULL AND created_command_id IS NULL)
        OR (endpoint = 'RESULT_RELEASE' AND created_command_id IS NOT NULL AND created_result_seq IS NULL))
);

CREATE TABLE external_audit (
    id                     bigint      GENERATED ALWAYS AS IDENTITY,
    occurred_at            timestamptz NOT NULL,
    action                 varchar(32) NOT NULL,
    actor_kind             varchar(8)  NOT NULL,
    actor_owner_account_id bigint,
    preset_at_action       varchar(32) NOT NULL,
    preset_to              varchar(32),
    result_seq             bigint,
    delivery_command_id    bigint,
    details                jsonb,
    CONSTRAINT external_audit_pkey PRIMARY KEY (id),
    CONSTRAINT external_audit_action_chk CHECK (action IN ('SCENARIO_CHANGED', 'CORRECTED_RESULT_CREATED', 'RESULTS_RELEASED', 'RESULT_DELIVERED')),
    CONSTRAINT external_audit_actor_kind_chk CHECK (actor_kind IN ('USER', 'SYSTEM')),
    CONSTRAINT external_audit_actor_chk CHECK ((actor_kind = 'USER') = (actor_owner_account_id IS NOT NULL)),
    CONSTRAINT external_audit_user_action_chk CHECK (actor_kind = 'SYSTEM' OR action <> 'RESULT_DELIVERED'),
    CONSTRAINT external_audit_system_action_chk CHECK (actor_kind = 'USER' OR action = 'RESULT_DELIVERED'),
    CONSTRAINT external_audit_preset_at_action_chk CHECK (preset_at_action IN ('NORMAL', 'UNAVAILABLE', 'THREE_TEMPORARY_FAILURES', 'LOST_RESPONSE_AFTER_EXECUTION', 'PERMANENT_CONTENT_REJECTION', 'EXECUTION_FAILURE', 'DELAYED_RESULT_10S', 'MANUAL_RESULT_DELIVERY')),
    CONSTRAINT external_audit_preset_to_chk CHECK (preset_to IS NULL OR preset_to IN ('NORMAL', 'UNAVAILABLE', 'THREE_TEMPORARY_FAILURES', 'LOST_RESPONSE_AFTER_EXECUTION', 'PERMANENT_CONTENT_REJECTION', 'EXECUTION_FAILURE', 'DELAYED_RESULT_10S', 'MANUAL_RESULT_DELIVERY')),
    CONSTRAINT external_audit_scenario_changed_chk CHECK ((action = 'SCENARIO_CHANGED') = (preset_to IS NOT NULL)),
    CONSTRAINT external_audit_result_ref_chk CHECK (
        (action = 'CORRECTED_RESULT_CREATED' AND result_seq IS NOT NULL)
        OR (action <> 'CORRECTED_RESULT_CREATED' AND result_seq IS NULL)),
    CONSTRAINT external_audit_command_ref_chk CHECK (
        (action = 'RESULTS_RELEASED' AND delivery_command_id IS NOT NULL)
        OR (action <> 'RESULTS_RELEASED' AND delivery_command_id IS NULL)),
    CONSTRAINT external_audit_actor_owner_fk FOREIGN KEY (actor_owner_account_id) REFERENCES owner_account (id),
    CONSTRAINT external_audit_result_fk FOREIGN KEY (result_seq) REFERENCES result (seq),
    CONSTRAINT external_audit_command_fk FOREIGN KEY (delivery_command_id) REFERENCES delivery_command (id)
);

CREATE INDEX result_task_seq_idx ON result (task_id, seq);
CREATE INDEX result_scheduled_delivery_idx ON result (scheduled_delivery_at)
    WHERE delivery_mode = 'AUTOMATIC' AND delivery_status = 'SCHEDULED_DELAY';
CREATE INDEX result_delivery_status_idx ON result (delivery_status);
CREATE INDEX result_created_at_idx ON result (created_at DESC);

CREATE INDEX delivery_command_created_at_idx ON delivery_command (created_at DESC);
CREATE INDEX delivery_command_owner_created_idx ON delivery_command (created_by_owner_account_id, created_at);

CREATE INDEX delivery_attempt_result_seq_idx ON delivery_attempt (result_seq);
CREATE INDEX delivery_attempt_status_started_idx ON delivery_attempt (status, started_at);
CREATE INDEX delivery_attempt_started_at_idx ON delivery_attempt (started_at DESC);

CREATE INDEX external_audit_occurred_at_idx ON external_audit (occurred_at DESC);
CREATE INDEX external_audit_actor_occurred_idx ON external_audit (actor_owner_account_id, occurred_at);
CREATE INDEX external_audit_action_occurred_idx ON external_audit (action, occurred_at);

REVOKE UPDATE, DELETE ON external_audit FROM PUBLIC;
