package com.hmall.item.inventory;

import com.hmall.item.domain.po.Item;
import java.util.List;
import java.util.Objects;

/** Prevents the old SPU endpoints from bypassing the normal-product SKU ledger. */
public final class InventoryMutationPolicy {
    private InventoryMutationPolicy() { }

    public static void requireLegacyRouteAllowed(List<Item> items) {
        if (items == null || items.isEmpty() || items.stream().anyMatch(item -> item == null
                || !Integer.valueOf(2).equals(item.getItemType()))) {
            throw new IllegalArgumentException("SKU_REQUIRED：普通商品库存必须通过带幂等键的 SKU 命令修改");
        }
        // Seckill has a separate reservation model and is not exposed as normal SKU inventory.
    }

    public static void sanitizeProductUpdate(Item current, Item update) {
        if (current == null) throw new IllegalArgumentException("商品不存在");
        if (Integer.valueOf(3).equals(current.getStatus())) {
            throw new IllegalArgumentException("已删除商品不能重新修改或上架");
        }
        if (update.getStatus() != null && (update.getStatus() < 1 || update.getStatus() > 3)) {
            throw new IllegalArgumentException("无效商品状态");
        }
        if (update.getCreater() != null && !Objects.equals(current.getCreater(), update.getCreater())) {
            throw new IllegalArgumentException("商品不能通过资料更新转移商家归属");
        }
        if (update.getItemType() != null && !Objects.equals(current.getItemType(), update.getItemType())) {
            throw new IllegalArgumentException("库存模式切换需要独立迁移，不能通过商品资料修改");
        }
        if (Integer.valueOf(2).equals(current.getItemType()) || update.getStock() == null) return;
        if (!Objects.equals(current.getStock(), update.getStock())) {
            throw new IllegalArgumentException("SKU_REQUIRED：商品资料更新不能独立修改库存");
        }
        // Metadata forms often echo the existing stock: omit it from the generated UPDATE.
        update.setStock(null);
    }
}
