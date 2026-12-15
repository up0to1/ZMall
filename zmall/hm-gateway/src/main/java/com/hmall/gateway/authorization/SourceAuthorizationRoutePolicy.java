package com.hmall.gateway.authorization;

import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/** Explicit HTTP route-to-capability policy. Unmapped non-public routes are denied by the filter. */
@Component
public class SourceAuthorizationRoutePolicy {
    private final AntPathMatcher paths = new AntPathMatcher();

    public Requirement classify(HttpMethod method, String path) {
        if (method == null || path == null) return null;
        if (paths.match("/orders/internal/**", path)) return null;
        if ("/shop/onboarding".equals(path) || paths.match("/shop/onboarding/**", path)) {
            return new Requirement("ACCOUNT", "account.access", "authenticated_account_request", Collections.<String>emptySet());
        }

        if (paths.match("/merchant/dashboard/**", path)) return store("analytics.dashboard.read", "merchant_dashboard", "aggregate");
        if (paths.match("/merchant/profile/**", path)) return store(isRead(method) ? "store.profile.read" : "store.profile.write", "store_profile", "store_profile");
        if (paths.match("/merchant/addresses/**", path)) return store(isRead(method) ? "store.address.read" : "store.address.write", "store_address_management", "store_address");
        if (paths.match("/orders/merchant/**", path)) return orderRequirement(method, path);
        if (paths.match("/comments/admin/**", path)) return store("comments.moderate", "merchant_comment_moderation", "comment");
        if (paths.match("/items/size-chart/shop/**", path) || "/items/size-chart/shop".equals(path)) {
            return store(isRead(method) ? "catalog.size_chart.read" : "catalog.size_chart.write", "merchant_size_chart", "size_chart");
        }
        if (paths.match("/items/admin/**", path)) return itemRequirement(method, path);
        if (paths.match("/shop/fans/**", path) || "/shop/fans/page".equals(path) || "/shop/fans/stats".equals(path)) {
            return store("shop.fans.read", "merchant_fan_analytics", "fan_aggregate");
        }
        if ("/shop/feed/page".equals(path)) return store("shop.feed.read", "merchant_feed_management", "shop_feed");
        if ("/shop/feed/upload".equals(path) || ("/shop/feed".equals(path) && HttpMethod.POST.equals(method))) {
            return store("shop.feed.write", "merchant_feed_management", "shop_feed");
        }
        if (paths.match("/shop/feed/*", path) && HttpMethod.DELETE.equals(method)) {
            return store("shop.feed.write", "merchant_feed_management", "shop_feed");
        }
        if (paths.match("/coupons/admin/**", path)) return store("marketing.coupon.manage", "merchant_coupon_management", "coupon");
        if (paths.match("/seckill/admin/**", path)) return store("marketing.seckill.manage", "merchant_seckill_management", "seckill_campaign");
        if ("/users/verify".equals(path)) return store("shop.workspace.access", "merchant_workspace", "shop_workspace");
        if ("/categories".equals(path) || path.startsWith("/categories/")) {
            return new Requirement("PLATFORM", "platform.catalog.category.manage", "platform_catalog_governance", set("category"));
        }

        if (isAccountPrivateRoute(method, path)) {
            return new Requirement("ACCOUNT", "account.access", "authenticated_account_request", Collections.<String>emptySet());
        }
        return null;
    }

    private Requirement orderRequirement(HttpMethod method, String path) {
        if (path.matches("/orders/merchant/[1-9][0-9]*/packages/[1-9][0-9]*/disputes/[1-9][0-9]*/reply")
                && HttpMethod.POST.equals(method)) {
            return store("orders.return.manage", "merchant_return_processing", "order_return");
        }
        if (path.matches("/orders/merchant/[^/]+/packages/[^/]+/returns(?:/.*)?")) {
            String[] segments = path.split("/", -1);
            if (!isCanonicalPositiveLong(segments[3]) || !isCanonicalPositiveLong(segments[5])) return null;
            if (segments.length == 9 && isCanonicalPositiveLong(segments[7]) && "freight".equals(segments[8])) {
                if (HttpMethod.POST.equals(method)) return store("orders.refund", "merchant_refund_processing", "order_refund");
                if (isRead(method)) return store("orders.detail.read", "merchant_order_detail", "order_summary", "order_details");
                return null;
            }
            if (isRead(method) && (segments.length == 7 || (segments.length == 8 && "receipts".equals(segments[7])) || (segments.length == 9
                    && isCanonicalPositiveLong(segments[7]) && "receipt".equals(segments[8])))) {
                return store("orders.detail.read", "merchant_order_detail", "order_summary", "order_details");
            }
            if (!HttpMethod.POST.equals(method) || segments.length != 8) return null;
            if ("decision".equals(segments[7]) || "inventory-explanation".equals(segments[7])) {
                return store("orders.return.manage", "merchant_return_processing", "order_return");
            }
            if ("receipt".equals(segments[7])) return store("orders.refund", "merchant_refund_processing", "order_refund");
            return null;
        }
        if ("/orders/merchant/page".equals(path) && isRead(method)) {
            return store("orders.read", "merchant_order_management", "order_summary");
        }
        if (path.matches("/orders/merchant/[^/]+") && !isOrderAnalyticsEndpoint(path)) {
            String orderId = path.substring("/orders/merchant/".length());
            if ((!HttpMethod.GET.equals(method) && !HttpMethod.HEAD.equals(method))
                    || !isCanonicalPositiveLong(orderId)) return null;
            return store("orders.detail.read", "merchant_order_detail",
                    "order_summary", "order_details", "fulfillment_contact");
        }
        if (path.matches("/orders/merchant/[^/]+/return-receipts")) {
            String orderId = path.substring("/orders/merchant/".length(),
                    path.length() - "/return-receipts".length());
            if (!HttpMethod.POST.equals(method) || !isCanonicalPositiveLong(orderId)) return null;
            return store("inventory.receipt.record", "merchant_inventory_receipt", "inventory_receipt");
        }
        if (path.matches("/orders/merchant/[1-9][0-9]*/packages") && isRead(method)) {
            return store("orders.detail.read", "merchant_order_detail", "order_summary", "order_details");
        }
        if (isRead(method)) {
            String capability = isOrderAnalyticsEndpoint(path) ? "orders.analytics.read" : "orders.read";
            return store(capability, "merchant_order_management", "order_summary");
        }
        if (path.contains("/ship")) return store("orders.fulfill", "merchant_order_fulfillment", "order_fulfillment");
        if (path.contains("/refund")) return store("orders.refund", "merchant_refund_processing", "order_refund");
        if (path.contains("return")) return store("orders.return.manage", "merchant_return_processing", "order_return");
        return store("orders.manage", "merchant_order_management", "order");
    }

    private boolean isOrderAnalyticsEndpoint(String path) {
        return "/orders/merchant/insights".equals(path)
                || "/orders/merchant/stats".equals(path)
                || "/orders/merchant/sales-trend".equals(path)
                || "/orders/merchant/top-items".equals(path)
                || "/orders/merchant/profit-stats".equals(path)
                || "/orders/merchant/profit-trend".equals(path);
    }

    private boolean isCanonicalPositiveLong(String value) {
        if (value == null || !value.matches("[1-9][0-9]*")) return false;
        try {
            return Long.toString(Long.parseLong(value)).equals(value);
        } catch (NumberFormatException invalidOrOutOfRange) {
            return false;
        }
    }

    private Requirement itemRequirement(HttpMethod method, String path) {
        if (path.startsWith("/items/admin/legacy-returns")) {
            return isRead(method) ? store("inventory.read", "merchant_inventory_management", "inventory")
                    : store("inventory.receipt.record", "merchant_inventory_receipt", "inventory_receipt");
        }
        if (path.startsWith("/items/admin/replenishment/")) {
            if (isRead(method)) {
                return store("inventory.read", "merchant_inventory_management", "inventory");
            }
            if (path.endsWith("/receipt-allocations")) {
                return store("inventory.receipt.record", "merchant_inventory_receipt", "inventory_receipt");
            }
            return store("inventory.adjust", "merchant_inventory_management", "inventory");
        }
        if (path.contains("/inventory/receipts")) {
            return store("inventory.receipt.record", "merchant_inventory_receipt", "inventory_receipt");
        }
        if (path.contains("/inventory/skus")) {
            return store(isRead(method) ? "inventory.read" : "inventory.catalog.manage", "merchant_sku_management", "sku_inventory");
        }
        if (path.contains("/stock/")) {
            return store(isRead(method) ? "inventory.read" : "inventory.adjust", "merchant_inventory_management", "inventory");
        }
        if (path.contains("/ai-stats/")) return store("analytics.ai.read", "merchant_ai_analytics", "ai_aggregate");
        if (path.contains("/ai-model/")) return store("catalog.ai_model.manage", "merchant_catalog_ai_management", "catalog_ai_task");
        if (path.contains("/oss/")) return store("catalog.media.upload", "merchant_catalog_media", "catalog_media");
        if (path.contains("/outfit/")) return store("catalog.outfit.manage", "merchant_outfit_management", "outfit_record");
        return store(isRead(method) ? "catalog.item.read" : "catalog.item.write", "merchant_catalog_management", "catalog_item");
    }

    private boolean isAccountPrivateRoute(HttpMethod method, String path) {
        if (path.equals("/users/login") || path.equals("/users/register")) return false;
        if (paths.match("/users/**", path) || paths.match("/addresses/**", path)
                || paths.match("/carts/**", path) || paths.match("/favorites/**", path)
                || paths.match("/wardrobe/**", path) || paths.match("/body-profile/**", path)
                || paths.match("/browse-history/**", path) || paths.match("/orders/**", path)
                || paths.match("/pay-orders/**", path) || paths.match("/credits/**", path)
                || paths.match("/quota/**", path) || paths.match("/coupons/user/**", path)
                || paths.match("/shop/follow/**", path) || paths.match("/items/outfit/**", path)
                || paths.match("/api/v1/outfit/**", path) || paths.match("/api/v1/model/result/**", path)
                || paths.match("/ws/**", path) || paths.match("/items/size-chart/recommend", path)
                || paths.match("/items/size-chart/recommend-**", path)
                || isConsumerCouponAction(method, path) || isConsumerSeckillAction(method, path)) {
            return true;
        }
        if ("/comments".equals(path) && !isRead(method)) return true;
        if ("/comments/follow-up".equals(path) && HttpMethod.POST.equals(method)) return true;
        if (path.matches("/comments/mine/[1-9][0-9]*") && isRead(method)) return true;
        return "/comments/upload".equals(path) && !isRead(method);
    }

    private boolean isConsumerCouponAction(HttpMethod method, String path) {
        if (!HttpMethod.POST.equals(method)) return false;
        return paths.match("/coupons/*/receive", path)
                || paths.match("/coupons/*/purchase", path)
                || paths.match("/coupons/*/use", path);
    }

    private boolean isConsumerSeckillAction(HttpMethod method, String path) {
        if (HttpMethod.POST.equals(method) && paths.match("/seckill/*", path)) return true;
        if (HttpMethod.GET.equals(method) && (paths.match("/seckill/result/*", path)
                || paths.match("/seckill/coupon/result/*", path))) return true;
        return HttpMethod.POST.equals(method) && paths.match("/seckill/coupon/*", path);
    }

    private boolean isRead(HttpMethod method) {
        return HttpMethod.GET.equals(method) || HttpMethod.HEAD.equals(method);
    }

    private Requirement store(String capability, String purpose, String... fields) {
        return new Requirement("STORE", capability, purpose, set(fields));
    }

    private Set<String> set(String... values) {
        return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(values)));
    }

    public static final class Requirement {
        private final String resourceType;
        private final String capability;
        private final String purpose;
        private final Set<String> fields;

        public Requirement(String resourceType, String capability, String purpose, Set<String> fields) {
            this.resourceType = resourceType;
            this.capability = capability;
            this.purpose = purpose;
            this.fields = fields;
        }
        public String getResourceType() { return resourceType; }
        public String getCapability() { return capability; }
        public String getPurpose() { return purpose; }
        public Set<String> getFields() { return fields; }
    }
}
