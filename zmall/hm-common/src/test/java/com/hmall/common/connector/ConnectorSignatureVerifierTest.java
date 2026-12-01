package com.hmall.common.connector;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ConnectorSignatureVerifierTest {
    private static final String SECRET = "connector-test-secret-with-at-least-32-bytes";
    private static final String PATH = "/connector/v1/catalog?limit=20&cursor=abc";
    private static final String NONCE = "0123456789abcdef";
    private final byte[] body = "{}".getBytes(StandardCharsets.UTF_8);

    @Test void acceptsMatchingRequestWithinFiveMinuteWindow() {
        String signature = ConnectorSignatureVerifier.sign(SECRET, "get", PATH, "1000", NONCE, body);
        assertTrue(ConnectorSignatureVerifier.verify(SECRET, "GET", PATH, "1000", NONCE, body, signature, 1300));
        assertFalse(ConnectorSignatureVerifier.verify(SECRET, "GET", PATH, "1000", NONCE, body, signature, 1301));
        assertFalse(ConnectorSignatureVerifier.verify(SECRET, "GET", PATH, "1000", NONCE, body, signature, 699));
    }

    @Test void rejectsAlteredRequestAndMalformedHeaders() {
        String signature = ConnectorSignatureVerifier.sign(SECRET, "GET", PATH, "1000", NONCE, body);
        assertFalse(ConnectorSignatureVerifier.verify(SECRET, "GET", PATH + "&merchantId=999", "1000", NONCE, body, signature, 1000));
        assertFalse(ConnectorSignatureVerifier.verify(SECRET, "POST", PATH, "1000", NONCE, body, signature, 1000));
        assertFalse(ConnectorSignatureVerifier.verify(SECRET, "GET", PATH, "1000", NONCE, new byte[]{1}, signature, 1000));
        assertFalse(ConnectorSignatureVerifier.verify(SECRET, "GET", PATH, "1000", "short", body, signature, 1000));
        assertFalse(ConnectorSignatureVerifier.verify(SECRET, "GET", PATH, "not-time", NONCE, body, signature, 1000));
    }

    @Test void accessContextCarriesServerResolvedScopesAndStoreIdentity() {
        ConnectorAccessContext context = new ConnectorAccessContext("key-1", 7, "store-a", java.util.Set.of("catalog:read"));
        assertTrue(context.allows("catalog:read"));
        assertFalse(context.allows("sales:read"));
        assertThrows(UnsupportedOperationException.class, () -> context.getScopes().add("sales:read"));
        assertThrows(IllegalArgumentException.class, () -> new ConnectorAccessContext("key-2", 7, " ", java.util.Set.of()));
    }

    @Test void requestAuthenticatorRejectsReplayAndEnforcesResolvedScope() {
        Set<String> usedNonces = new HashSet<>();
        ConnectorCredential credential = new ConnectorCredential("key-a", SECRET, 7, "store-a", java.util.Set.of("catalog:read"));
        ConnectorRequestAuthenticator authenticator = new ConnectorRequestAuthenticator(
                key -> "key-a".equals(key) ? java.util.Optional.of(credential) : java.util.Optional.empty(),
                (key, nonce, expires) -> usedNonces.add(key + ":" + nonce),
                Clock.fixed(Instant.ofEpochSecond(1000), ZoneOffset.UTC));
        String signature = ConnectorSignatureVerifier.sign(SECRET, "GET", PATH, "1000", NONCE, body);
        ConnectorAccessContext context = authenticator.authenticate("key-a", "GET", PATH, "1000", NONCE, body, signature);
        assertEquals("store-a", context.getStoreId());
        assertSame(context, authenticator.requireScope(context, "catalog:read"));
        assertThrows(ConnectorRequestAuthenticator.Unauthorized.class,
                () -> authenticator.authenticate("key-a", "GET", PATH, "1000", NONCE, body, signature));
        assertThrows(ConnectorRequestAuthenticator.Forbidden.class,
                () -> authenticator.requireScope(context, "sales:read"));
        assertTrue(credential.toString().contains("[REDACTED]"));
        assertFalse(credential.toString().contains(SECRET));
    }

    @Test void credentialRegistryRejectsDuplicateKeysAndDoesNotExposeSecrets() {
        ConnectorCredential first = new ConnectorCredential("key-a", SECRET, 7, "store-a", java.util.Set.of("catalog:read"));
        ConnectorCredentialRegistry registry = new ConnectorCredentialRegistry(java.util.List.of(first));
        assertSame(first, registry.resolve("key-a").orElseThrow());
        assertTrue(registry.resolve("unknown").isEmpty());
        assertThrows(IllegalArgumentException.class,
                () -> new ConnectorCredentialRegistry(java.util.List.of(first, first)));
    }

    @Test void credentialRegistryLoadsServerManagedJsonWithoutEchoingSecretsOnFailure() {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var registry = ConnectorCredentialRegistry.fromJson(
                "[{\"key_id\":\"key-a\",\"secret\":\"connector-test-secret-with-at-least-32-bytes\","
                        + "\"merchant_id\":7,\"store_id\":\"store-a\",\"scopes\":[\"catalog:read\"]}]", mapper);
        assertEquals(7L, registry.resolve("key-a").orElseThrow().getAccessContext().getMerchantId());
        assertTrue(registry.resolve("key-a").orElseThrow().getAccessContext().allows("catalog:read"));
        var error = assertThrows(IllegalArgumentException.class, () -> ConnectorCredentialRegistry.fromJson(
                "[{\"key_id\":\"key-a\",\"secret\":\"private-secret-should-not-leak\"}]", mapper));
        assertFalse(error.getMessage().contains("private-secret"));
    }

    @Test void cursorIsStableAndBoundToResourceAndAuthorizedStoreRange() {
        ConnectorAccessContext context = new ConnectorAccessContext("key-a", 7, "zmall:store-a", java.util.Set.of("catalog:read"));
        String cursor = ConnectorCursorCodec.encode("catalog", context, 25, 100);
        ConnectorCursorCodec.Position position = ConnectorCursorCodec.decode(cursor, "catalog", context);
        assertEquals(25L, position.getAfterId());
        assertEquals(100L, position.getHighWaterId());
        assertThrows(IllegalArgumentException.class, () -> ConnectorCursorCodec.decode(cursor, "inventory", context));
        ConnectorAccessContext otherStore = new ConnectorAccessContext("key-b", 7, "zmall:store-b", java.util.Set.of("catalog:read"));
        assertThrows(IllegalArgumentException.class, () -> ConnectorCursorCodec.decode(cursor, "catalog", otherStore));
        assertThrows(IllegalArgumentException.class, () -> ConnectorCursorCodec.decode("bad-cursor", "catalog", context));
    }
}
