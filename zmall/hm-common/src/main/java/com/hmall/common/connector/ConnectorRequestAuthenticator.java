package com.hmall.common.connector;

import java.time.Clock;
import java.util.Objects;
import java.util.Optional;

/** Resolves identity and scopes from server-owned credentials and consumes nonces atomically. */
public final class ConnectorRequestAuthenticator {
    @FunctionalInterface public interface CredentialResolver { Optional<ConnectorCredential> resolve(String keyId); }
    @FunctionalInterface public interface NonceStore { boolean claim(String keyId, String nonce, long expiresAtEpochSeconds); }

    public static class Unauthorized extends RuntimeException {
        public Unauthorized() { super("Invalid connector authentication"); }
    }
    public static class Forbidden extends RuntimeException {
        public Forbidden() { super("Connector credential does not include the required scope"); }
    }

    private final CredentialResolver credentials;
    private final NonceStore nonces;
    private final Clock clock;

    public ConnectorRequestAuthenticator(CredentialResolver credentials, NonceStore nonces, Clock clock) {
        this.credentials = Objects.requireNonNull(credentials, "credentials");
        this.nonces = Objects.requireNonNull(nonces, "nonces");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public ConnectorAccessContext authenticate(String keyId, String method, String pathAndQuery,
                                                String timestamp, String nonce, byte[] body, String signature) {
        if (keyId == null || !keyId.matches("[A-Za-z0-9._-]{1,96}")) throw new Unauthorized();
        ConnectorCredential credential = credentials.resolve(keyId).orElseThrow(Unauthorized::new);
        long now = clock.instant().getEpochSecond();
        if (!ConnectorSignatureVerifier.verify(credential.getSecret(), method, pathAndQuery, timestamp,
                nonce, body, signature, now)) throw new Unauthorized();
        long expiresAt = Long.parseLong(timestamp) + 300;
        if (!nonces.claim(keyId, nonce, expiresAt)) throw new Unauthorized();
        return credential.getAccessContext();
    }

    public ConnectorAccessContext requireScope(ConnectorAccessContext context, String requiredScope) {
        if (context == null || requiredScope == null || !context.allows(requiredScope)) throw new Forbidden();
        return context;
    }
}
