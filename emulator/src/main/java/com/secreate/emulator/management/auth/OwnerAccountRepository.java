package com.secreate.emulator.management.auth;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public class OwnerAccountRepository {

    private final JdbcTemplate jdbcTemplate;

    public OwnerAccountRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<OwnerAccount> findByLogin(String login) {
        try {
            return Optional.ofNullable(jdbcTemplate.queryForObject(
                    "SELECT id, login, password_hash, display_name, active FROM owner_account WHERE login = ?",
                    (rs, rowNum) -> new OwnerAccount(
                            rs.getLong("id"),
                            rs.getString("login"),
                            rs.getString("password_hash"),
                            rs.getString("display_name"),
                            rs.getBoolean("active")),
                    login));
        } catch (EmptyResultDataAccessException e) {
            return Optional.empty();
        }
    }
}
