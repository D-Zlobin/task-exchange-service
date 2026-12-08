-- Демонстрационный владелец независимой консоли эмулятора (WP-02-03).
-- Логин фиксирован, хэш BCrypt от демонстрационного пароля owner-password;
-- повторное применение миграции не создаёт дублей и не меняет учётную запись.
INSERT INTO owner_account (login, password_hash, display_name, active, created_at)
VALUES ('owner', '$2b$10$SsZaU2rLO4P2f7POEoMR.eZZmZfKoLdNRaJ47EcbY60vvrXj9IHP2',
        'Владелец внешнего сервиса', true, now())
ON CONFLICT (login) DO NOTHING;
