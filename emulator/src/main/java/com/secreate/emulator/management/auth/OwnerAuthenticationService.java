package com.secreate.emulator.management.auth;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * Проверка учётных данных владельца только по собственной БД эмулятора.
 * Одинаковая ошибка на несуществующий логин, неверный пароль и деактивированную
 * учётную запись — без раскрытия, какая именно часть данных неверна.
 */
@Service
public class OwnerAuthenticationService {

    static final String BAD_CREDENTIALS_MESSAGE = "Неверный логин или пароль владельца";

    private final OwnerAccountRepository ownerAccountRepository;
    private final PasswordEncoder passwordEncoder;

    public OwnerAuthenticationService(OwnerAccountRepository ownerAccountRepository, PasswordEncoder passwordEncoder) {
        this.ownerAccountRepository = ownerAccountRepository;
        this.passwordEncoder = passwordEncoder;
    }

    public OwnerAccount authenticate(String login, String password) {
        OwnerAccount account = ownerAccountRepository.findByLogin(login).orElse(null);
        if (account == null || !account.active() || !passwordEncoder.matches(password, account.passwordHash())) {
            throw new OwnerAuthenticationException();
        }
        return account;
    }
}
