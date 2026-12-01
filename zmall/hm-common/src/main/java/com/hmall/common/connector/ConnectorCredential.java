package com.hmall.common.connector;

import java.util.Set;

/** Server-side credential material. Implementations must source it from a secret manager, not request data. */
public final class ConnectorCredential {
    private final String keyId;
    private final String secret;
    private final ConnectorAccessContext accessContext;
    private final long shopGeneration;

    public ConnectorCredential(String keyId, String secret, long merchantId, String storeId, Set<String> scopes) {
        this(keyId, secret, merchantId, storeId, scopes, 0);
    }

    public ConnectorCredential(String keyId, String secret, long merchantId, String storeId, Set<String> scopes, long shopGeneration) {
        if (keyId == null || keyId.trim().isEmpty() || secret == null
                || secret.getBytes(java.nio.charset.StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException("Invalid connector credential");
        }
        this.keyId = keyId;
        this.secret = secret;
        if (shopGeneration < 0) throw new IllegalArgumentException("Invalid store generation");
        this.shopGeneration = shopGeneration;
        this.accessContext = new ConnectorAccessContext(keyId, merchantId, storeId, scopes);
    }

    public String getKeyId() { return keyId; }
    public long getShopGeneration() { return shopGeneration; }
    String getSecret() { return secret; }
    public ConnectorAccessContext getAccessContext() { return accessContext; }
    public String sign(String method, String pathAndQuery, String timestamp, String nonce, byte[] body) {
        return ConnectorSignatureVerifier.sign(secret, method, pathAndQuery, timestamp, nonce, body);
    }

    @Override public String toString() { return "ConnectorCredential{keyId='" + keyId + "', secret=[REDACTED]}"; }
}
