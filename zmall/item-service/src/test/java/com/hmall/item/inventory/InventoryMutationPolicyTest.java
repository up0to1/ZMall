package com.hmall.item.inventory;

import com.hmall.item.domain.po.Item;
import org.junit.jupiter.api.Test;
import java.util.Arrays;
import java.util.Collections;
import static org.junit.jupiter.api.Assertions.*;

class InventoryMutationPolicyTest {
    private Item item(int type, int stock) {
        Item item = new Item(); item.setId(1L); item.setItemType(type); item.setStock(stock);
        return item;
    }

    @Test void normalProductCannotBypassSkuLedgerThroughOldEndpoint() {
        assertThrows(IllegalArgumentException.class,
                () -> InventoryMutationPolicy.requireLegacyRouteAllowed(Collections.singletonList(item(1, 5))));
        assertThrows(IllegalArgumentException.class,
                () -> InventoryMutationPolicy.requireLegacyRouteAllowed(Arrays.asList(item(2, 5), item(1, 5))));
    }

    @Test void onlySeckillCanUseProductStock() {
        assertThrows(IllegalArgumentException.class, () -> InventoryMutationPolicy.requireLegacyRouteAllowed(Collections.singletonList(item(1, 5))));
        assertDoesNotThrow(() -> InventoryMutationPolicy.requireLegacyRouteAllowed(Collections.singletonList(item(2, 5))));
    }

    @Test void metadataUpdateCannotSilentlyChangeNormalProductStock() {
        Item current = item(1, 5);
        Item change = item(1, 6);
        assertThrows(IllegalArgumentException.class, () -> InventoryMutationPolicy.sanitizeProductUpdate(current, change));
        Item unchanged = item(1, 5);
        InventoryMutationPolicy.sanitizeProductUpdate(current, unchanged);
        assertNull(unchanged.getStock());
        Item legacy = item(1, 6);
        assertThrows(IllegalArgumentException.class, () -> InventoryMutationPolicy.sanitizeProductUpdate(current, legacy));
    }
}
