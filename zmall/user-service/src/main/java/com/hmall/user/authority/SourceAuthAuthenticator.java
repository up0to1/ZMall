package com.hmall.user.authority;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

@Component
public class SourceAuthAuthenticator {
    private static final Duration CLOCK_SKEW = Duration.ofSeconds(60);
    private static final Duration NONCE_TTL = Duration.ofMinutes(3);
    private final SourceAuthProperties properties;
    private final SourceAuthNonceStore nonceStore;
    private final Clock clock;

    @Autowired
    public SourceAuthAuthenticator(SourceAuthProperties properties, SourceAuthNonceStore nonceStore) {
        this(properties, nonceStore, Clock.systemUTC());
    }

    SourceAuthAuthenticator(SourceAuthProperties properties, SourceAuthNonceStore nonceStore, Clock clock) {
        this.properties = properties;
        this.nonceStore = nonceStore;
        this.clock = clock;
    }

    public String authenticate(String clientId, String timestamp, String nonce, String signature,
                               String method, String path, byte[] body) {
        Map<String, String> clients = properties.getClientSecrets();
        String secret = clients.get(clientId);
        if (secret == null || secret.length() < 32) {
            throw new SourceAuthException("CLIENT_NOT_CONFIGURED");
        }
        long timestampMillis;
        try {
            timestampMillis = Long.parseLong(timestamp);
        } catch (RuntimeException e) {
            throw new SourceAuthException("INVALID_TIMESTAMP");
        }
        long nowMillis = clock.millis();
        if (timestampMillis < nowMillis - CLOCK_SKEW.toMillis()
                || timestampMillis > nowMillis + CLOCK_SKEW.toMillis()) {
            throw new SourceAuthException("TIMESTAMP_OUT_OF_RANGE");
        }
        if (nonce == null || !nonce.matches("[A-Za-z0-9._~-]{16,128}")) {
            throw new SourceAuthException("INVALID_NONCE");
        }
        String expected = SourceAuthSignature.sign(clientId, method, path, timestamp, nonce, body, secret);
        if (!SourceAuthSignature.constantTimeEquals(expected, signature)) {
            throw new SourceAuthException("INVALID_SIGNATURE");
        }
        Instant expiresAt = Instant.ofEpochMilli(timestampMillis).plus(NONCE_TTL);
        if (!nonceStore.consumeOnce(clientId, nonce, expiresAt)) {
            throw new SourceAuthException("REPLAYED_NONCE");
        }
        return clientId;
    }

    public interface SourceAuthNonceStore {
        boolean consumeOnce(String clientId, String nonce, Instant expiresAt);
    }

    public static final class SourceAuthException extends RuntimeException {
        private final String reasonCode;

        public SourceAuthException(String reasonCode) {
            super(reasonCode);
            this.reasonCode = reasonCode;
        }

        public String getReasonCode() {
            return reasonCode;
        }
    }
}
