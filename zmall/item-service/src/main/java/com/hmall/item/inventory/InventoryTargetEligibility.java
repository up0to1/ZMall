package com.hmall.item.inventory;

import java.util.Set;

/** Fail-closed catalog-state checks for stock mutations against the authoritative catalog. */
final class InventoryTargetEligibility {
    private static final Set<Integer> REGULAR_ITEM_TYPES = Set.of(1);
    private static final Set<Integer> MUTABLE_ITEM_STATUSES = Set.of(1, 2);
    private static final Set<Integer> KNOWN_SKU_STATUSES = Set.of(0, 1);

    private InventoryTargetEligibility() { }

    static void requireParent(Integer itemType, Integer itemStatus) {
        if (itemType == null || itemStatus == null
                || !REGULAR_ITEM_TYPES.contains(itemType) || !MUTABLE_ITEM_STATUSES.contains(itemStatus)) {
            throw new IllegalArgumentException("秒杀、未知或已删除商品不允许收货或调整库存");
        }
    }

    static void requireSkuStatus(Integer skuStatus) {
        if (skuStatus == null || !KNOWN_SKU_STATUSES.contains(skuStatus)) {
            throw new IllegalArgumentException("SKU 状态未知，不能执行库存操作");
        }
    }
}
