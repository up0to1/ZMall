package com.hmall.common.connector;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Objects;

/** Persistent replay guard. Database errors fail closed; expired rows are pruned opportunistically. */
public final class JdbcConnectorNonceStore implements ConnectorRequestAuthenticator.NonceStore {
    private final JdbcTemplate jdbc;

    public JdbcConnectorNonceStore(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    }

    @Override public boolean claim(String keyId, String nonce, long expiresAtEpochSeconds) {
        if (keyId == null || !keyId.matches("[A-Za-z0-9._-]{1,96}")
                || nonce == null || !nonce.matches("[A-Za-z0-9_-]{16,128}") || expiresAtEpochSeconds <= 0) {
            throw new IllegalArgumentException("Invalid nonce claim");
        }
        jdbc.update("DELETE FROM connector_request_nonce WHERE expires_at < NOW(6) LIMIT 1000");
        try {
            jdbc.update("INSERT INTO connector_request_nonce (key_id, nonce, expires_at) VALUES (?, ?, ?)",
                    keyId, nonce, Timestamp.from(Instant.ofEpochSecond(expiresAtEpochSeconds)));
            return true;
        } catch (DuplicateKeyException replay) {
            return false;
        }
    }
}
