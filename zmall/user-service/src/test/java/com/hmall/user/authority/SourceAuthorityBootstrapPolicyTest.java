package com.hmall.user.authority;

import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SourceAuthorityBootstrapPolicyTest {
    @Test
    void bootstrapPlatformGovernanceDoesNotGrantMerchantOperation() {
        Map<String, SourceAuthorityBootstrapPolicy.Scope> scope = SourceAuthorityBootstrapPolicy.validate(
                Collections.singleton("platform.store.governance.read"));

        assertEquals(Collections.singleton("platform_governance"),
                scope.get("platform.store.governance.read").getPurposes());
        assertEquals(Collections.singleton("store_summary"),
                scope.get("platform.store.governance.read").getFields());
    }

    @Test
    void categoryAdministrationIsAnExplicitPlatformGovernanceCapability() {
        Map<String, SourceAuthorityBootstrapPolicy.Scope> scope = SourceAuthorityBootstrapPolicy.validate(
                Collections.singleton("platform.catalog.category.manage"));

        assertEquals(Collections.singleton("platform_catalog_governance"),
                scope.get("platform.catalog.category.manage").getPurposes());
        assertEquals(Collections.singleton("category"),
                scope.get("platform.catalog.category.manage").getFields());
    }

    @Test
    void bootstrapRejectsUnknownAndMerchantCapabilities() {
        assertThrows(IllegalArgumentException.class,
                () -> SourceAuthorityBootstrapPolicy.validate(Collections.singleton("inventory.adjust")));
        assertThrows(IllegalArgumentException.class,
                () -> SourceAuthorityBootstrapPolicy.validate(Collections.singleton("platform.root")));
    }
}
