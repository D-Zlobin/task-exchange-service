package com.secreate.backend.security;

import com.secreate.backend.security.api.UserInfo;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.UUID;

/**
 * Вход, выход и выпуск серверных сессий. Неверный логин, несовпадение пароля
 * и неактивная учётная запись дают одну и ту же 401 без раскрытия существования
 * логина (в том числе за счёт сверки с фиктивным хэшем при отсутствии записи).
 */
@Service
public class AuthService {

    // Действительный по формату BCrypt-хэш: сверка выполняется всегда, чтобы
    // время ответа не выдавало существование логина.
    private static final String DUMMY_HASH =
            "$2b$10$ZvhFyXp1xuAx3zzgcZqq8OXp4UFeOO5wxZfm.1qG9ys14NRYZsV6.";

    private final UserRepository users;
    private final SessionRepository sessions;
    private final PasswordEncoder passwordEncoder;
    private final SecurityProperties properties;
    private final SecureRandom secureRandom = new SecureRandom();

    AuthService(UserRepository users, SessionRepository sessions,
                PasswordEncoder passwordEncoder, SecurityProperties properties) {
        this.users = users;
        this.sessions = sessions;
        this.passwordEncoder = passwordEncoder;
        this.properties = properties;
    }

    /**
     * Проверяет логин/пароль и создаёт новую серверную сессию. Предъявленная
     * действующая сессия отзывается — идентификатор сессии сменяется при входе.
     */
    @Transactional
    public CreatedSession login(String login, String password, String presentedToken) {
        UserRepository.UserRecord user = users.findByLogin(login)
                .filter(UserRepository.UserRecord::active)
                .orElse(null);
        String hash = user != null ? user.passwordHash() : DUMMY_HASH;
        if (!passwordEncoder.matches(password, hash)) {
            throw new InvalidCredentialsException();
        }

        OffsetDateTime now = OffsetDateTime.now();
        if (presentedToken != null) {
            sessions.revokeByTokenHash(Sha256.hex(presentedToken), now);
        }
        sessions.deleteExpired(now);

        String token = newSessionToken();
        sessions.insert(UUID.randomUUID(), Sha256.hex(token), user.id(), now, now.plus(properties.sessionTtl()));
        users.updateLastLoginAt(user.id(), now);
        return new CreatedSession(token, now.plus(properties.sessionTtl()), toUserInfo(user));
    }

    /** Отзывает текущую серверную сессию (POST /api/auth/logout). */
    @Transactional
    public void logout(AuthenticatedUser principal) {
        sessions.revokeById(principal.sessionId(), OffsetDateTime.now());
    }

    private UserInfo toUserInfo(UserRepository.UserRecord user) {
        return new UserInfo(user.login(), user.displayName(), user.role());
    }

    private String newSessionToken() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public record CreatedSession(String token, OffsetDateTime expiresAt, UserInfo userInfo) {
    }
}
