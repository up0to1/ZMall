package com.hmall.common.connector;

import java.util.Objects;

/** Small boundary helper for signed connector endpoints; request identity never comes from query/body fields. */
public final class ConnectorRequestSupport {
    private ConnectorRequestSupport() { }

    public static ConnectorAccessContext authenticate(ConnectorRequestAuthenticator authenticator,
            String keyId, String method, String pathAndQuery, String timestamp, String nonce,
            byte[] body, String signature, String requiredScope) {
        Objects.requireNonNull(authenticator, "authenticator");
        ConnectorAccessContext context = authenticator.authenticate(keyId, method, pathAndQuery,
                timestamp, nonce, body, signature);
        return authenticator.requireScope(context, requiredScope);
    }
}
