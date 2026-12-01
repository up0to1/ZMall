package com.hmall.common.connector;

import java.util.Collections;
import java.util.Objects;
import java.util.Set;

/** Authenticated connector identity. Values are resolved from the server-side key registry, never request fields. */
public final class ConnectorAccessContext {
    private final String keyId;
    private final long merchantId;
    private final String storeId;
    private final Set<String> scopes;

    public ConnectorAccessContext(String keyId, long merchantId, String storeId, Set<String> scopes) {
        if (keyId == null || keyId.trim().isEmpty() || merchantId <= 0 || storeId == null || storeId.trim().isEmpty()) {
            throw new IllegalArgumentException("Invalid connector identity");
        }
        this.keyId = keyId;
        this.merchantId = merchantId;
        this.storeId = storeId;
        this.scopes = Collections.unmodifiableSet(Set.copyOf(Objects.requireNonNull(scopes, "scopes")));
    }

    public String getKeyId() { return keyId; }
    public long getMerchantId() { return merchantId; }
    public String getStoreId() { return storeId; }
    public Set<String> getScopes() { return scopes; }
    public boolean allows(String scope) { return scopes.contains(scope); }
}
