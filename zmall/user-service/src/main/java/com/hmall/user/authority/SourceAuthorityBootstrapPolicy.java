package com.hmall.user.authority;

import java.util.Map;
import java.util.Collections;
import java.util.HashMap;
import java.util.Set;

public final class SourceAuthorityBootstrapPolicy {
    private SourceAuthorityBootstrapPolicy() { }

    public static Map<String, Scope> validate(Set<String> capabilities) {
        if (capabilities == null || capabilities.isEmpty()) {
            throw new IllegalArgumentException("At least one explicit platform capability is required");
        }
        Map<String, Scope> supported = new HashMap<>();
        supported.put("platform.store.governance.read", new Scope(
                Collections.singleton("platform_governance"), Collections.singleton("store_summary")));
        supported.put("platform.store.integration.manage", new Scope(
                Collections.singleton("platform_integration_management"), Collections.singleton("platform_integration")));
        supported.put("platform.store.statistics.read", new Scope(
                Collections.singleton("platform_statistics"), Collections.singleton("platform_aggregate")));
        supported.put("platform.catalog.category.manage", new Scope(
                Collections.singleton("platform_catalog_governance"), Collections.singleton("category")));

        Map<String, Scope> result = new HashMap<>();
        for (String capability : capabilities) {
            Scope scope = supported.get(capability);
            if (scope == null) {
                throw new IllegalArgumentException("Unsupported initial platform capability");
            }
            result.put(capability, scope);
        }
        return Collections.unmodifiableMap(result);
    }

    public static Scope scopeFor(String capability) {
        return validate(Collections.singleton(capability)).get(capability);
    }

    public static final class Scope {
        private final Set<String> purposes;
        private final Set<String> fields;

        public Scope(Set<String> purposes, Set<String> fields) {
            this.purposes = purposes;
            this.fields = fields;
        }
        public Set<String> getPurposes() { return purposes; }
        public Set<String> getFields() { return fields; }
    }
}
