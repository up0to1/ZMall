package com.hmall.common.connector;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class SourceAuthorizationLeaseTest {
    private final String secret = "isolated-source-lease-secret-at-least-32-bytes";
    private final String binding = SourceAuthorizationLease.binding("test", 41L, "7", "inventory.adjust",
            "merchant_inventory_management", Set.of("inventory"), "operation-1", "decision-1");

    @Test void validLeaseBindsActorStoreActionAndOperation() {
        String token = SourceAuthorizationLease.issue(secret, binding, Instant.now());
        SourceAuthorizationLease.verify(secret, token, binding).requireValid();
        assertThrows(SecurityException.class, () -> SourceAuthorizationLease.verify(secret, token, binding + "other"));
        assertThrows(SecurityException.class, () -> SourceAuthorizationLease.verify(secret, token + "a", binding));
    }

    @Test void expiredOrFutureDatedLeaseCannotAuthorizeACommit() {
        String expired = SourceAuthorizationLease.issue(secret, binding, Instant.now().minusSeconds(6));
        String future = SourceAuthorizationLease.issue(secret, binding, Instant.now().plusSeconds(6));
        assertThrows(SecurityException.class, () -> SourceAuthorizationLease.verify(secret, expired, binding));
        assertThrows(SecurityException.class, () -> SourceAuthorizationLease.verify(secret, future, binding));
    }
}
