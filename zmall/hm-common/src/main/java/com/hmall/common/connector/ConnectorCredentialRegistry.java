package com.hmall.common.connector;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Immutable credential index. Production construction must use externally managed secret material. */
public final class ConnectorCredentialRegistry implements ConnectorRequestAuthenticator.CredentialResolver {
    private final Map<String, ConnectorCredential> credentials;
    private final java.util.function.Predicate<ConnectorCredential> currentStore;

    public ConnectorCredentialRegistry(Collection<ConnectorCredential> entries) {
        this(entries, credential -> true);
    }
    private ConnectorCredentialRegistry(Collection<ConnectorCredential> entries, java.util.function.Predicate<ConnectorCredential> currentStore) {
        this.currentStore = currentStore;
        Map<String, ConnectorCredential> indexed = new LinkedHashMap<>();
        for (ConnectorCredential credential : entries) {
            if (credential == null || indexed.putIfAbsent(credential.getKeyId(), credential) != null) {
                throw new IllegalArgumentException("Duplicate or invalid connector key id");
            }
        }
        this.credentials = java.util.Collections.unmodifiableMap(indexed);
    }

    /** Parses externally supplied secret configuration without ever including raw input in exceptions. */
    public static ConnectorCredentialRegistry fromJson(String json, ObjectMapper mapper) {
        return fromJson(json, mapper, credential -> true);
    }
    public static ConnectorCredentialRegistry fromJson(String json, ObjectMapper mapper, java.util.function.Predicate<ConnectorCredential> currentStore) {
        if (json == null || json.trim().isEmpty()) return new ConnectorCredentialRegistry(java.util.Collections.emptyList());
        try {
            JsonNode root = mapper.readTree(json);
            if (root == null || !root.isArray()) throw new IllegalArgumentException();
            ArrayList<ConnectorCredential> entries = new ArrayList<>();
            for (JsonNode node : root) {
                JsonNode keyId = node.get("key_id"), secret = node.get("secret"), merchant = node.get("merchant_id");
                JsonNode store = node.get("store_id"), scopeList = node.get("scopes");
                if (!node.isObject() || keyId == null || !keyId.isTextual() || secret == null || !secret.isTextual()
                        || merchant == null || !merchant.canConvertToLong() || merchant.longValue() <= 0
                        || store == null || !store.isTextual() || scopeList == null || !scopeList.isArray()) {
                    throw new IllegalArgumentException();
                }
                LinkedHashSet<String> scopes = new LinkedHashSet<>();
                for (JsonNode scope : scopeList) {
                    if (!scope.isTextual() || scope.textValue().trim().isEmpty() || !scopes.add(scope.textValue())) {
                        throw new IllegalArgumentException();
                    }
                }
                JsonNode generation=node.get("shop_generation");
                if(generation!=null && (!generation.isIntegralNumber() || !generation.canConvertToLong())) throw new IllegalArgumentException();
                entries.add(new ConnectorCredential(keyId.textValue(), secret.textValue(), merchant.longValue(),
                        store.textValue(), scopes,generation==null ? 0 : generation.longValue()));
            }
            return new ConnectorCredentialRegistry(entries,currentStore);
        } catch (Exception invalid) {
            throw new IllegalArgumentException("Invalid connector credential configuration");
        }
    }

    @Override public Optional<ConnectorCredential> resolve(String keyId) {
        return Optional.ofNullable(credentials.get(keyId)).filter(currentStore);
    }

    /** Finds exactly one configured outbound identity; ambiguous store routing fails closed. */
    public ConnectorCredential requireMerchantScope(long merchantId, String scope) {
        ConnectorCredential match = null;
        for (ConnectorCredential credential : credentials.values()) {
            ConnectorAccessContext context = credential.getAccessContext();
            if (context.getMerchantId() == merchantId && context.allows(scope) && currentStore.test(credential)) {
                if (match != null) throw new IllegalStateException("Ambiguous connector destination identity");
                match = credential;
            }
        }
        if (match == null) throw new IllegalStateException("Connector destination is not configured");
        return match;
    }
}
