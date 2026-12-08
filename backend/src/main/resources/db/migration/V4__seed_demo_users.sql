-- WP-02-01: серверные сессии внутренних ролей и демонстрационные пользователи.
-- Сущность user_sessions — docs/contracts/main-db.md §3.2 (владелец записи: модуль security);
-- состав колонок и ограничения соответствуют контракту БД.
-- Миграция сознательно повторяема: DDL через IF NOT EXISTS, seed через ON CONFLICT —
-- повторное применение не падает и не создаёт дублей (проверяется профильными тестами).

CREATE TABLE IF NOT EXISTS user_sessions (
    id            uuid        NOT NULL,
    token_hash    char(64)    NOT NULL,
    user_id       uuid        NOT NULL,
    created_at    timestamptz NOT NULL,
    expires_at    timestamptz NOT NULL,
    last_seen_at  timestamptz NOT NULL,
    revoked_at    timestamptz,

    CONSTRAINT user_sessions_pkey PRIMARY KEY (id),
    CONSTRAINT user_sessions_token_hash_key UNIQUE (token_hash),
    CONSTRAINT user_sessions_user_fkey FOREIGN KEY (user_id) REFERENCES users (id),
    CONSTRAINT user_sessions_token_hash_format_check CHECK (token_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT user_sessions_revoked_after_created_check
        CHECK (revoked_at IS NULL OR revoked_at >= created_at)
);

-- Поиск сессий пользователя при очистке и входе (main-db §8: sessions (user_id)).
CREATE INDEX IF NOT EXISTS user_sessions_user_idx ON user_sessions (user_id);

-- Демонстрационные пользователи внутренних ролей (логины/пароли закреплены
-- координатором шага 2, см. docs/plan/STATUS.md). Пароли хранятся только в виде
-- BCrypt-хэшей; открытые пароли в БД не попадают. Фиксированные UUID стабильны
-- между окружениями; повторное применение сводит значения к этим же полям.
INSERT INTO users (id, login, password_hash, role, display_name, active, created_at)
VALUES
    ('00000000-0000-0000-0000-000000000001', 'initiator',
     '$2b$10$ZvhFyXp1xuAx3zzgcZqq8OXp4UFeOO5wxZfm.1qG9ys14NRYZsV6.',
     'INITIATOR', 'Демо-инициатор', true, now()),
    ('00000000-0000-0000-0000-000000000002', 'operator',
     '$2b$10$FRYjIs2ef.9iC1WadufWfOa/UeQuqhBHBWpnSO5sAYGcQY1LNLqaK',
     'OPERATOR', 'Демо-оператор', true, now()),
    ('00000000-0000-0000-0000-000000000003', 'manager',
     '$2b$10$C9ThyVIjeA8lkTIfClzXD.eEmC6T42B6t1ZC.TB5xTHZe3zB3Hce.',
     'MANAGER', 'Демо-руководитель', true, now())
ON CONFLICT (login) DO UPDATE SET
    password_hash = EXCLUDED.password_hash,
    role          = EXCLUDED.role,
    display_name  = EXCLUDED.display_name,
    active        = EXCLUDED.active;
