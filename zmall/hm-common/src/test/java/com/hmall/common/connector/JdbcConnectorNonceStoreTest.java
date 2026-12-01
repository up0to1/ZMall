package com.hmall.common.connector;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

class JdbcConnectorNonceStoreTest {
    @Test void rejectsReplaysButFailsClosedWhenDatabaseIsUnavailable() {
        FakeJdbc jdbc = new FakeJdbc();
        JdbcConnectorNonceStore store = new JdbcConnectorNonceStore(jdbc);
        assertTrue(store.claim("key-1", "0123456789abcdef", 1300));
        assertEquals(1, jdbc.insertCount);
        jdbc.duplicate = true;
        assertFalse(store.claim("key-1", "0123456789abcdef", 1300));
        jdbc.failure = true;
        assertThrows(IllegalStateException.class, () -> store.claim("key-1", "other-nonce-12345", 1300));
    }

    private static final class FakeJdbc extends JdbcTemplate {
        int insertCount;
        boolean duplicate, failure;
        @Override public int update(String sql) { return 0; }
        @Override public int update(String sql, Object... args) {
            if (failure) throw new IllegalStateException("database offline");
            insertCount++;
            if (duplicate) throw new DuplicateKeyException("duplicate");
            return 1;
        }
    }
}
