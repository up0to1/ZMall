package com.hmall.common.connector;

import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class ConnectorRequestSupportTest {
    @Test void authenticatesServerBoundIdentityAndRejectsMissingScope() {
        String secret = "0123456789abcdef0123456789abcdef";
        var credential = new ConnectorCredential("source-1", secret, 71L, "store-a", Set.of("catalog:read"));
        var auth = new ConnectorRequestAuthenticator(id -> Optional.of(credential), (id, nonce, expiry) -> true,
                Clock.fixed(Instant.ofEpochSecond(1_800_000_000L), ZoneOffset.UTC));
        String timestamp = "1800000000", nonce = "nonce_0123456789";
        String path = "/connector/v1/catalog?limit=10";
        String signature = ConnectorSignatureVerifier.sign(secret, "GET", path, timestamp, nonce, new byte[0]);
        var context = ConnectorRequestSupport.authenticate(auth, "source-1", "GET", path, timestamp, nonce,
                new byte[0], signature, "catalog:read");
        assertEquals(71L, context.getMerchantId());
        assertEquals("store-a", context.getStoreId());
        assertThrows(ConnectorRequestAuthenticator.Forbidden.class, () -> ConnectorRequestSupport.authenticate(
                auth, "source-1", "GET", path, timestamp, nonce, new byte[0], signature, "inventory:read"));
    }
}
