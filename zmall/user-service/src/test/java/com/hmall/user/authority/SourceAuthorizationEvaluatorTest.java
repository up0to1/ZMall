package com.hmall.user.authority;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceAuthorizationEvaluatorTest {

    private final SourceAuthorizationEvaluator evaluator = new SourceAuthorizationEvaluator();
    private final Instant now = Instant.parse("2026-10-25T08:00:00Z");

    @Test
    void explicitActiveStoreGrantAllowsOnlyItsStoreCapabilityAndPurpose() {
        SourceAuthorizationEvaluator.Decision result = evaluator.evaluate(
                request("STORE", "shop-17", "catalog.item.read", "merchant_catalog", "name", "price"),
                snapshot(true, grant("STORE", "shop-17", "catalog.item.read", "merchant_catalog",
                        "name", "price")), now);

        assertTrue(result.isAllowed());
        assertEquals("shop-17", result.getResolvedResourceId());
    }

    @Test
    void managerLabelOrPlatformGovernanceDoesNotGrantMerchantStoreAction() {
        SourceAuthorizationEvaluator.Decision result = evaluator.evaluate(
                request("STORE", "shop-17", "inventory.adjust", "inventory_operation", "quantity"),
                snapshot(true, grant("PLATFORM", "zm-site", "platform.storegovernance", "platform_governance",
                        "store_id")) , now);

        assertEquals("NO_EXPLICIT_GRANT", result.getReasonCode());
    }

    @Test
    void currentFrozenAccountDeniesEvenWhenCapabilityGrantStillExists() {
        SourceAuthorizationEvaluator.Decision result = evaluator.evaluate(
                request("STORE", "shop-17", "catalog.item.read", "merchant_catalog", "name"),
                snapshot(false, grant("STORE", "shop-17", "catalog.item.read", "merchant_catalog", "name")), now);

        assertEquals("ACCOUNT_INACTIVE", result.getReasonCode());
    }

    @Test
    void requestedFieldsAndPurposeMustBeCoveredByOneExplicitGrant() {
        SourceAuthorizationEvaluator.Decision result = evaluator.evaluate(
                request("STORE", "shop-17", "catalog.item.read", "order_export", "name", "cost_price"),
                snapshot(true, grant("STORE", "shop-17", "catalog.item.read", "merchant_catalog", "name")), now);

        assertEquals("SCOPE_MISMATCH", result.getReasonCode());
    }

    @Test
    void omittedStoreScopeIsDeniedWhenMoreThanOneStoreMatches() {
        SourceAuthorizationEvaluator.Decision result = evaluator.evaluate(
                request("STORE", null, "catalog.item.read", "merchant_catalog", "name"),
                snapshot(true,
                        grant("STORE", "shop-17", "catalog.item.read", "merchant_catalog", "name"),
                        grant("STORE", "shop-18", "catalog.item.read", "merchant_catalog", "name")), now);

        assertEquals("STORE_SCOPE_REQUIRED", result.getReasonCode());
    }

    @Test
    void accountScopeRequiresApprovedPurposeAndEmptyFieldProjection() {
        SourceAuthorizationEvaluator.Decision wrongPurpose = evaluator.evaluate(
                request("ACCOUNT", "41", "account.access", "export_account_secrets"),
                snapshot(true), now);
        SourceAuthorizationEvaluator.Decision requestedSensitiveField = evaluator.evaluate(
                request("ACCOUNT", "41", "account.access", "authenticated_account_request", "password"),
                snapshot(true), now);

        assertEquals("NO_EXPLICIT_GRANT", wrongPurpose.getReasonCode());
        assertEquals("NO_EXPLICIT_GRANT", requestedSensitiveField.getReasonCode());
    }

    private SourceAuthorizationEvaluator.Request request(String type, String resourceId, String capability,
                                                          String purpose, String... fields) {
        return new SourceAuthorizationEvaluator.Request("zm-site", 41L, type, resourceId, capability, purpose,
                new HashSet<>(Arrays.asList(fields)), "correlation-1");
    }

    private SourceAuthorizationEvaluator.Snapshot snapshot(boolean active,
                                                            SourceAuthorizationEvaluator.Grant... grants) {
        return new SourceAuthorizationEvaluator.Snapshot(true, active, 3L, Arrays.asList(grants));
    }

    private SourceAuthorizationEvaluator.Grant grant(String resourceType, String resourceId, String capability,
                                                      String purpose, String... fields) {
        return new SourceAuthorizationEvaluator.Grant("zm-site", resourceType, resourceId, capability,
                Collections.singleton(purpose), new HashSet<>(Arrays.asList(fields)),
                5L, 7L, true, null);
    }
}
