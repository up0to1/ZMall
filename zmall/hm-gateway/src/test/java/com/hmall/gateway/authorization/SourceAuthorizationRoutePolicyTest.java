package com.hmall.gateway.authorization;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class SourceAuthorizationRoutePolicyTest {
    private final SourceAuthorizationRoutePolicy policy = new SourceAuthorizationRoutePolicy();

    @Test
    void merchantOnboardingUsesTheApplicantsAccountScope() {
        for (HttpMethod method : Set.of(HttpMethod.GET, HttpMethod.POST, HttpMethod.PUT, HttpMethod.DELETE)) {
            assertEquals("ACCOUNT", policy.classify(method, "/shop/onboarding").getResourceType());
            assertEquals("account.access", policy.classify(method, "/shop/onboarding/41/withdraw").getCapability());
        }
    }

    @Test
    void merchantInventoryMutationHasExplicitStoreCapability() {
        SourceAuthorizationRoutePolicy.Requirement requirement = policy.classify(HttpMethod.PUT,
                "/items/admin/inventory/skus/sku-3/status");

        assertEquals("STORE", requirement.getResourceType());
        assertEquals("inventory.catalog.manage", requirement.getCapability());
    }

    @Test
    void roleOrPathNameDoesNotMakePublicShopFeedAdmin() {
        assertEquals("shop.feed.write", policy.classify(HttpMethod.POST, "/shop/feed").getCapability());
        assertNull(policy.classify(HttpMethod.GET, "/shop/feed/2001"));
    }

    @Test
    void platformCategoryGovernanceIsNotAStoreCapability() {
        SourceAuthorizationRoutePolicy.Requirement requirement = policy.classify(HttpMethod.DELETE, "/categories/7");

        assertEquals("PLATFORM", requirement.getResourceType());
        assertEquals("platform.catalog.category.manage", requirement.getCapability());
    }

    @Test
    void merchantOrderDetailRequiresAnExplicitGrantForFullFulfillmentData() {
        SourceAuthorizationRoutePolicy.Requirement requirement = policy.classify(HttpMethod.GET,
                "/orders/merchant/41");

        assertEquals("STORE", requirement.getResourceType());
        assertEquals("orders.detail.read", requirement.getCapability());
        assertEquals("merchant_order_detail", requirement.getPurpose());
        assertEquals(Set.of("order_summary", "order_details", "fulfillment_contact"), requirement.getFields());
    }

    @Test
    void merchantOrderPageUsesSummaryReadCapabilityInsteadOfBeingParsedAsAnOrderId() {
        SourceAuthorizationRoutePolicy.Requirement requirement = policy.classify(HttpMethod.GET,
                "/orders/merchant/page");

        assertEquals("STORE", requirement.getResourceType());
        assertEquals("orders.read", requirement.getCapability());
        assertEquals("merchant_order_management", requirement.getPurpose());
        assertEquals(Set.of("order_summary"), requirement.getFields());
    }

    @Test
    void headAndOnlyCanonicalPositiveDecimalIdsUseSensitiveOrderDetailCapability() {
        assertEquals("orders.detail.read", policy.classify(HttpMethod.HEAD,
                "/orders/merchant/41").getCapability());
        assertNull(policy.classify(HttpMethod.GET, "/orders/merchant/+41"));
        assertNull(policy.classify(HttpMethod.GET, "/orders/merchant/0x29"));
        assertNull(policy.classify(HttpMethod.GET, "/orders/merchant/041"));
    }

    @Test
    void nonCanonicalReturnReceiptIdsCannotFallBackToReturnManagement() {
        assertNull(policy.classify(HttpMethod.POST, "/orders/merchant/+41/return-receipts"));
    }

    @Test
    void returnReceiptRequiresInventoryReceiptCapabilityNotReturnManagement() {
        SourceAuthorizationRoutePolicy.Requirement requirement = policy.classify(HttpMethod.POST,
                "/orders/merchant/41/return-receipts");

        assertEquals("STORE", requirement.getResourceType());
        assertEquals("inventory.receipt.record", requirement.getCapability());
        assertEquals("merchant_inventory_receipt", requirement.getPurpose());
        assertEquals(Set.of("inventory_receipt"), requirement.getFields());
    }

    @Test
    void newReturnEndpointsRequireDistinctStoreAndBuyerGrants() {
        String returns = "/orders/merchant/41/packages/51/returns";
        assertEquals("orders.detail.read", policy.classify(HttpMethod.GET, returns).getCapability());
        assertEquals("orders.return.manage", policy.classify(HttpMethod.POST, returns + "/decision").getCapability());
        assertEquals("orders.return.manage", policy.classify(HttpMethod.POST, returns + "/inventory-explanation").getCapability());
        assertNull(policy.classify(HttpMethod.GET, returns + "/inventory-explanation"));
        assertEquals("orders.refund", policy.classify(HttpMethod.POST, returns + "/receipt").getCapability());
        assertEquals("orders.detail.read", policy.classify(HttpMethod.GET, returns + "/receipts").getCapability());
        assertEquals("orders.detail.read", policy.classify(HttpMethod.GET, returns + "/71/receipt").getCapability());
        assertNull(policy.classify(HttpMethod.POST, "/orders/merchant/41/packages/+51/returns/receipt"));
        assertNull(policy.classify(HttpMethod.POST, returns + "/unknown"));
        assertNull(policy.classify(HttpMethod.POST, "/orders/internal/mallwork-buyer-returns"));
        assertAccountScope(HttpMethod.POST, "/orders/returns");
        assertAccountScope(HttpMethod.GET, "/comments/mine/42");
        assertAccountScope(HttpMethod.POST, "/comments/follow-up");
        assertStore(HttpMethod.POST, returns + "/71/freight", "orders.refund");
        assertStore(HttpMethod.GET, returns + "/71/freight", "orders.detail.read");
        assertNull(policy.classify(HttpMethod.POST, returns + "/-1/freight"));
        assertStore(HttpMethod.POST, "/orders/merchant/41/packages/51/disputes/61/reply", "orders.return.manage");
    }

    @Test
    void accountPrivateRoutesReceiveCurrentAccountCheck() {
        SourceAuthorizationRoutePolicy.Requirement requirement = policy.classify(HttpMethod.GET, "/addresses");

        assertEquals("ACCOUNT", requirement.getResourceType());
        assertEquals("account.access", requirement.getCapability());
    }

    @Test
    void consumerCouponAndSeckillActionsUseAccountScope() {
        assertAccountScope(HttpMethod.POST, "/coupons/12/receive");
        assertAccountScope(HttpMethod.POST, "/coupons/12/purchase");
        assertAccountScope(HttpMethod.POST, "/coupons/12/use");
        assertAccountScope(HttpMethod.POST, "/seckill/12");
        assertAccountScope(HttpMethod.GET, "/seckill/result/12");
        assertAccountScope(HttpMethod.POST, "/seckill/coupon/12");
        assertAccountScope(HttpMethod.GET, "/seckill/coupon/result/12");
    }

    @Test
    void everyProtectedControllerFamilyHasAnExplicitCurrentCapabilityMapping() {
        assertStore(HttpMethod.GET, "/merchant/dashboard/overview", "analytics.dashboard.read");
        assertStore(HttpMethod.PUT, "/merchant/profile", "store.profile.write");
        assertStore(HttpMethod.POST, "/merchant/addresses", "store.address.write");
        assertStore(HttpMethod.GET, "/orders/merchant/stats", "orders.analytics.read");
        assertStore(HttpMethod.PUT, "/orders/merchant/41/ship", "orders.fulfill");
        assertStore(HttpMethod.PUT, "/orders/merchant/41/refund", "orders.refund");
        assertStore(HttpMethod.PUT, "/orders/merchant/41/approve-return", "orders.return.manage");
        assertStore(HttpMethod.PUT, "/orders/merchant/41/reject-return", "orders.return.manage");
        assertStore(HttpMethod.GET, "/comments/admin/page", "comments.moderate");
        assertStore(HttpMethod.GET, "/items/size-chart/shop/list", "catalog.size_chart.read");
        assertStore(HttpMethod.POST, "/items/admin/inventory/receipts", "inventory.receipt.record");
        assertStore(HttpMethod.GET, "/items/admin/replenishment/overview", "inventory.read");
        assertStore(HttpMethod.GET, "/items/admin/replenishment/purchases", "inventory.read");
        assertStore(HttpMethod.PUT, "/items/admin/replenishment/policies", "inventory.adjust");
        assertStore(HttpMethod.POST, "/items/admin/replenishment/purchases", "inventory.adjust");
        assertStore(HttpMethod.POST, "/items/admin/replenishment/receipt-allocations", "inventory.receipt.record");
        assertStore(HttpMethod.GET, "/items/admin/inventory/skus/12", "inventory.read");
        assertStore(HttpMethod.PUT, "/items/admin/stock/adjust/12", "inventory.adjust");
        assertStore(HttpMethod.GET, "/items/admin/ai-stats/overview", "analytics.ai.read");
        assertStore(HttpMethod.GET, "/items/admin/ai-model/tasks/12", "catalog.ai_model.manage");
        assertStore(HttpMethod.GET, "/items/admin/oss/sts", "catalog.media.upload");
        assertStore(HttpMethod.GET, "/items/admin/outfit/records", "catalog.outfit.manage");
        assertStore(HttpMethod.POST, "/items/admin", "catalog.item.write");
        assertStore(HttpMethod.GET, "/shop/fans/page", "shop.fans.read");
        assertStore(HttpMethod.GET, "/shop/feed/page", "shop.feed.read");
        assertStore(HttpMethod.POST, "/shop/feed/upload", "shop.feed.write");
        assertStore(HttpMethod.DELETE, "/shop/feed/42", "shop.feed.write");
        assertStore(HttpMethod.GET, "/coupons/admin/page", "marketing.coupon.manage");
        assertStore(HttpMethod.PUT, "/seckill/admin/12/status/1", "marketing.seckill.manage");
        assertStore(HttpMethod.GET, "/users/verify", "shop.workspace.access");

        SourceAuthorizationRoutePolicy.Requirement categoryUpdate = policy.classify(HttpMethod.PUT, "/categories/42");
        assertEquals("PLATFORM", categoryUpdate.getResourceType());
        assertEquals("platform.catalog.category.manage", categoryUpdate.getCapability());
    }

    @Test
    void everyExplicitMerchantOrderAnalyticsRouteUsesTheAnalyticsCapability() {
        assertEquals("orders.analytics.read", policy.classify(HttpMethod.GET,
                "/orders/merchant/stats").getCapability());
        assertEquals("orders.analytics.read", policy.classify(HttpMethod.GET,
                "/orders/merchant/sales-trend").getCapability());
        assertEquals("orders.analytics.read", policy.classify(HttpMethod.GET,
                "/orders/merchant/top-items").getCapability());
        assertEquals("orders.analytics.read", policy.classify(HttpMethod.GET,
                "/orders/merchant/profit-stats").getCapability());
        assertEquals("orders.analytics.read", policy.classify(HttpMethod.GET,
                "/orders/merchant/profit-trend").getCapability());
        assertEquals("orders.read", policy.classify(HttpMethod.GET,
                "/orders/merchant/page").getCapability());
    }

    @Test
    void internalSalesEvidenceRouteIsDeniedAtTheExternalGateway() {
        assertNull(policy.classify(HttpMethod.GET, "/orders/internal/replenishment/sales"));
    }

    @Test
    void unknownRoutesRemainUnmappedForDefaultDeny() {
        assertNull(policy.classify(HttpMethod.POST, "/unreviewed/privileged-action"));
    }

    private void assertAccountScope(HttpMethod method, String path) {
        SourceAuthorizationRoutePolicy.Requirement requirement = policy.classify(method, path);
        assertEquals("ACCOUNT", requirement.getResourceType(), path);
        assertEquals("account.access", requirement.getCapability(), path);
    }

    private void assertStore(HttpMethod method, String path, String capability) {
        SourceAuthorizationRoutePolicy.Requirement requirement = policy.classify(method, path);
        assertEquals("STORE", requirement.getResourceType(), path);
        assertEquals(capability, requirement.getCapability(), path);
    }
}
