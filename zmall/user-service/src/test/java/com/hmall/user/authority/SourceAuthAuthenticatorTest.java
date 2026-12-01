package com.hmall.user.authority;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SourceAuthAuthenticatorTest {
    private static final String CLIENT = "mall-work";
    private static final String SECRET = "0123456789abcdef0123456789abcdef";
    private static final String PATH = "/users/internal/source-authority/check";
    private static final String NONCE = "nonce-value-000001";
    private static final String BODY = "{\"sourceInstanceId\":\"zmall-primary\"}";
    private static final String TIMESTAMP = "1792915200000";

    @Test
    void springConstructsAuthenticatorUsingItsConfiguredDependencies() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(SourceAuthProperties.class, SourceAuthProperties::new);
            context.registerBean(SourceAuthAuthenticator.SourceAuthNonceStore.class,
                    () -> (clientId, nonce, expiresAt) -> true);
            context.register(SourceAuthAuthenticator.class);
            context.refresh();

            assertNotNull(context.getBean(SourceAuthAuthenticator.class));
        }
    }

    @Test
    void validSignatureCanBeUsedOnlyOnce() {
        FakeNonceStore nonces = new FakeNonceStore();
        SourceAuthAuthenticator authenticator = authenticator(nonces);
        byte[] body = BODY.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String signature = SourceAuthSignature.sign(CLIENT, "POST", PATH, TIMESTAMP, NONCE, body, SECRET);

        assertEquals(CLIENT, authenticator.authenticate(CLIENT, TIMESTAMP, NONCE, signature, "POST", PATH, body));
        assertEquals("REPLAYED_NONCE", assertThrows(SourceAuthAuthenticator.SourceAuthException.class,
                () -> authenticator.authenticate(CLIENT, TIMESTAMP, NONCE, signature, "POST", PATH, body))
                .getReasonCode());
    }

    @Test
    void signatureIsBoundToMethodPathAndExactBody() {
        SourceAuthAuthenticator authenticator = authenticator(new FakeNonceStore());
        byte[] body = BODY.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String signature = SourceAuthSignature.sign(CLIENT, "POST", PATH, TIMESTAMP, NONCE, body, SECRET);

        assertEquals("INVALID_SIGNATURE", assertThrows(SourceAuthAuthenticator.SourceAuthException.class,
                () -> authenticator.authenticate(CLIENT, TIMESTAMP, NONCE, signature, "POST",
                        PATH + "/other", body)).getReasonCode());
    }

    private SourceAuthAuthenticator authenticator(FakeNonceStore nonceStore) {
        SourceAuthProperties properties = new SourceAuthProperties();
        Map<String, String> secrets = new HashMap<>();
        secrets.put(CLIENT, SECRET);
        properties.setClientSecrets(secrets);
        Clock clock = Clock.fixed(Instant.parse("2026-10-25T08:00:00Z"), ZoneOffset.UTC);
        return new SourceAuthAuthenticator(properties, nonceStore, clock);
    }

    private static final class FakeNonceStore implements SourceAuthAuthenticator.SourceAuthNonceStore {
        private final Set<String> used = new HashSet<>();
        @Override
        public boolean consumeOnce(String clientId, String nonce, Instant expiresAt) {
            return used.add(clientId + ":" + nonce);
        }
    }
}
