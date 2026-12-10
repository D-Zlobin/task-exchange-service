-- WP-07-01: демонстрационные нагрузочные учётные записи основного приложения.
-- Логины/пароли закреплены координатором шага 7 (docs/plan/STATUS.md):
--   load-initiator-01…14 / load-initiator-password  (14 инициаторов профиля П18)
--   load-operator-01…04 / load-operator-password    (4 оператора)
--   load-manager-01…02  / load-manager-password     (2 руководителя)
-- Владелец внешнего сервиса сюда не входит (у него отдельная консоль эмулятора).
-- Пароли — только локальные демонстрационные, в БД попадают только BCrypt-хэши.
-- Миграция повторяема, как V4: ON CONFLICT сводит записи к этим же полям,
-- повторное применение не падает и не создаёт дублей. Фиксированные UUID
-- стабильны между окружениями и совпадают с константами генератора датасета
-- scripts/demo/ (датасет ссылается на эти учётные записи).

INSERT INTO users (id, login, password_hash, role, display_name, active, created_at)
VALUES
    ('00000000-0000-0000-0000-000000000101', 'load-initiator-01',
     '$2b$10$8.9Wq5eXJcZessTwx4xsnuY2TfhSOmuCSSEA9ApJvHKEiqAA64STe',
     'INITIATOR', 'Нагрузочный инициатор 01', true, now()),
    ('00000000-0000-0000-0000-000000000102', 'load-initiator-02',
     '$2b$10$8.9Wq5eXJcZessTwx4xsnuY2TfhSOmuCSSEA9ApJvHKEiqAA64STe',
     'INITIATOR', 'Нагрузочный инициатор 02', true, now()),
    ('00000000-0000-0000-0000-000000000103', 'load-initiator-03',
     '$2b$10$8.9Wq5eXJcZessTwx4xsnuY2TfhSOmuCSSEA9ApJvHKEiqAA64STe',
     'INITIATOR', 'Нагрузочный инициатор 03', true, now()),
    ('00000000-0000-0000-0000-000000000104', 'load-initiator-04',
     '$2b$10$8.9Wq5eXJcZessTwx4xsnuY2TfhSOmuCSSEA9ApJvHKEiqAA64STe',
     'INITIATOR', 'Нагрузочный инициатор 04', true, now()),
    ('00000000-0000-0000-0000-000000000105', 'load-initiator-05',
     '$2b$10$8.9Wq5eXJcZessTwx4xsnuY2TfhSOmuCSSEA9ApJvHKEiqAA64STe',
     'INITIATOR', 'Нагрузочный инициатор 05', true, now()),
    ('00000000-0000-0000-0000-000000000106', 'load-initiator-06',
     '$2b$10$8.9Wq5eXJcZessTwx4xsnuY2TfhSOmuCSSEA9ApJvHKEiqAA64STe',
     'INITIATOR', 'Нагрузочный инициатор 06', true, now()),
    ('00000000-0000-0000-0000-000000000107', 'load-initiator-07',
     '$2b$10$8.9Wq5eXJcZessTwx4xsnuY2TfhSOmuCSSEA9ApJvHKEiqAA64STe',
     'INITIATOR', 'Нагрузочный инициатор 07', true, now()),
    ('00000000-0000-0000-0000-000000000108', 'load-initiator-08',
     '$2b$10$8.9Wq5eXJcZessTwx4xsnuY2TfhSOmuCSSEA9ApJvHKEiqAA64STe',
     'INITIATOR', 'Нагрузочный инициатор 08', true, now()),
    ('00000000-0000-0000-0000-000000000109', 'load-initiator-09',
     '$2b$10$8.9Wq5eXJcZessTwx4xsnuY2TfhSOmuCSSEA9ApJvHKEiqAA64STe',
     'INITIATOR', 'Нагрузочный инициатор 09', true, now()),
    ('00000000-0000-0000-0000-00000000010a', 'load-initiator-10',
     '$2b$10$8.9Wq5eXJcZessTwx4xsnuY2TfhSOmuCSSEA9ApJvHKEiqAA64STe',
     'INITIATOR', 'Нагрузочный инициатор 10', true, now()),
    ('00000000-0000-0000-0000-00000000010b', 'load-initiator-11',
     '$2b$10$8.9Wq5eXJcZessTwx4xsnuY2TfhSOmuCSSEA9ApJvHKEiqAA64STe',
     'INITIATOR', 'Нагрузочный инициатор 11', true, now()),
    ('00000000-0000-0000-0000-00000000010c', 'load-initiator-12',
     '$2b$10$8.9Wq5eXJcZessTwx4xsnuY2TfhSOmuCSSEA9ApJvHKEiqAA64STe',
     'INITIATOR', 'Нагрузочный инициатор 12', true, now()),
    ('00000000-0000-0000-0000-00000000010d', 'load-initiator-13',
     '$2b$10$8.9Wq5eXJcZessTwx4xsnuY2TfhSOmuCSSEA9ApJvHKEiqAA64STe',
     'INITIATOR', 'Нагрузочный инициатор 13', true, now()),
    ('00000000-0000-0000-0000-00000000010e', 'load-initiator-14',
     '$2b$10$8.9Wq5eXJcZessTwx4xsnuY2TfhSOmuCSSEA9ApJvHKEiqAA64STe',
     'INITIATOR', 'Нагрузочный инициатор 14', true, now()),
    ('00000000-0000-0000-0000-000000000201', 'load-operator-01',
     '$2b$10$9oIbjrApc/3tyrBNw2xT9e5bwShDnZFgkI5vdUzEDcH6GWyCT/Ix.',
     'OPERATOR', 'Нагрузочный оператор 01', true, now()),
    ('00000000-0000-0000-0000-000000000202', 'load-operator-02',
     '$2b$10$9oIbjrApc/3tyrBNw2xT9e5bwShDnZFgkI5vdUzEDcH6GWyCT/Ix.',
     'OPERATOR', 'Нагрузочный оператор 02', true, now()),
    ('00000000-0000-0000-0000-000000000203', 'load-operator-03',
     '$2b$10$9oIbjrApc/3tyrBNw2xT9e5bwShDnZFgkI5vdUzEDcH6GWyCT/Ix.',
     'OPERATOR', 'Нагрузочный оператор 03', true, now()),
    ('00000000-0000-0000-0000-000000000204', 'load-operator-04',
     '$2b$10$9oIbjrApc/3tyrBNw2xT9e5bwShDnZFgkI5vdUzEDcH6GWyCT/Ix.',
     'OPERATOR', 'Нагрузочный оператор 04', true, now()),
    ('00000000-0000-0000-0000-000000000301', 'load-manager-01',
     '$2b$10$/0I1ZgTy8BACBG2lmqjY2Oa8gbRZuPtvLfGefQHbjxVSrlbBujk0G',
     'MANAGER', 'Нагрузочный руководитель 01', true, now()),
    ('00000000-0000-0000-0000-000000000302', 'load-manager-02',
     '$2b$10$/0I1ZgTy8BACBG2lmqjY2Oa8gbRZuPtvLfGefQHbjxVSrlbBujk0G',
     'MANAGER', 'Нагрузочный руководитель 02', true, now())
ON CONFLICT (login) DO UPDATE SET
    password_hash = EXCLUDED.password_hash,
    role          = EXCLUDED.role,
    display_name  = EXCLUDED.display_name,
    active        = EXCLUDED.active;
