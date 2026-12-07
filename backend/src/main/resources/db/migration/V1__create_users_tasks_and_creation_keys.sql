-- WP-01-01: пользователи, задания и ключи создания основной БД.
-- Сущности: docs/contracts/main-db.md §3.1 (users), §3.3 (tasks), §3.6 (creation_keys);
-- ограничения длины согласованы с TaskCreateRequest OpenAPI основного приложения.
-- user_sessions, очередь, операции, результаты, история и прочие сущности — в пакетах WP-01-03/WP-01-04.

CREATE EXTENSION IF NOT EXISTS pg_trgm;

CREATE TABLE users (
    id            uuid         NOT NULL,
    login         varchar(64)  NOT NULL,
    password_hash text         NOT NULL,
    role          text         NOT NULL,
    display_name  varchar(128) NOT NULL,
    active        boolean      NOT NULL,
    created_at    timestamptz  NOT NULL,
    last_login_at timestamptz,

    CONSTRAINT users_pkey PRIMARY KEY (id),
    CONSTRAINT users_login_key UNIQUE (login),
    CONSTRAINT users_login_length_check CHECK (char_length(login) BETWEEN 1 AND 64),
    CONSTRAINT users_role_check CHECK (role IN ('INITIATOR', 'OPERATOR', 'MANAGER'))
);

-- Задания и исправленные копии. business_task_id — стабильный бизнес-ключ на всю жизнь
-- задания, включая все повторные доставки; PK, суррогатные ключи не вводятся.
CREATE TABLE tasks (
    business_task_id        uuid        NOT NULL,
    initiator_id            uuid        NOT NULL,
    title                   varchar(255) NOT NULL,
    description             text        NOT NULL,
    origin_business_task_id uuid,
    accepted_at             timestamptz,
    created_at              timestamptz NOT NULL,

    CONSTRAINT tasks_pkey PRIMARY KEY (business_task_id),
    CONSTRAINT tasks_initiator_fkey FOREIGN KEY (initiator_id) REFERENCES users (id),
    CONSTRAINT tasks_origin_fkey FOREIGN KEY (origin_business_task_id) REFERENCES tasks (business_task_id),
    CONSTRAINT tasks_title_length_check CHECK (char_length(title) BETWEEN 1 AND 255),
    CONSTRAINT tasks_description_length_check CHECK (char_length(description) BETWEEN 1 AND 4000),
    CONSTRAINT tasks_origin_not_self_check
        CHECK (origin_business_task_id IS NULL OR origin_business_task_id <> business_task_id),
    CONSTRAINT tasks_accepted_after_created_check
        CHECK (accepted_at IS NULL OR accepted_at >= created_at)
);

-- Реестр инициатора: фильтр по инициатору с сортировкой по убыванию created_at (main-db §8).
CREATE INDEX tasks_initiator_created_at_idx ON tasks (initiator_id, created_at DESC);

-- Поиск реестра по названию и описанию (main-db §8: pg_trgm-индексы).
CREATE INDEX tasks_title_trgm_idx ON tasks USING gin (title gin_trgm_ops);
CREATE INDEX tasks_description_trgm_idx ON tasks USING gin (description gin_trgm_ops);

-- Исходное задание исправленной копии: точечный поиск копий по оригиналу
-- и поддержка самоссылочного FK без сканирования tasks.
CREATE INDEX tasks_origin_idx ON tasks (origin_business_task_id);

-- Ключи идемпотентности создания задания: уникальность в пределах инициатора,
-- одно задание на ключ, хэш канонических полей запроса (SHA-256 hex).
CREATE TABLE creation_keys (
    initiator_id     uuid         NOT NULL,
    idempotency_key  varchar(255) NOT NULL,
    request_hash     char(64)     NOT NULL,
    business_task_id uuid         NOT NULL,
    created_at       timestamptz  NOT NULL,

    CONSTRAINT creation_keys_pkey PRIMARY KEY (initiator_id, idempotency_key),
    CONSTRAINT creation_keys_business_task_id_key UNIQUE (business_task_id),
    CONSTRAINT creation_keys_initiator_fkey FOREIGN KEY (initiator_id) REFERENCES users (id),
    CONSTRAINT creation_keys_task_fkey FOREIGN KEY (business_task_id) REFERENCES tasks (business_task_id),
    CONSTRAINT creation_keys_key_length_check CHECK (char_length(idempotency_key) BETWEEN 1 AND 255),
    CONSTRAINT creation_keys_request_hash_check CHECK (request_hash ~ '^[0-9a-f]{64}$')
);
