package com.hmall.item.inventory;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class InventoryTargetEligibilityTest {
    @Test
    void acceptsRegularProductsInKnownNonDeletedStatesAndKnownSkuStates() {
        assertDoesNotThrow(() -> InventoryTargetEligibility.requireParent(1, 1));
        assertDoesNotThrow(() -> InventoryTargetEligibility.requireParent(1, 2));
        assertDoesNotThrow(() -> InventoryTargetEligibility.requireSkuStatus(0));
        assertDoesNotThrow(() -> InventoryTargetEligibility.requireSkuStatus(1));
    }

    @Test
    void rejectsDeletedOrNonRegularProductsAndUnknownParentStates() {
        for (Integer itemType : new Integer[]{null, 2, 99}) {
            assertThrows(IllegalArgumentException.class,
                    () -> InventoryTargetEligibility.requireParent(itemType, 1));
        }
        for (Integer status : new Integer[]{null, 0, 3, 99}) {
            assertThrows(IllegalArgumentException.class,
                    () -> InventoryTargetEligibility.requireParent(1, status));
        }
    }

    @Test
    void rejectsUnknownSkuStatusButAllowsRestockingDisabledSku() {
        assertDoesNotThrow(() -> InventoryTargetEligibility.requireSkuStatus(0));
        for (Integer status : new Integer[]{null, 2, 99}) {
            assertThrows(IllegalArgumentException.class,
                    () -> InventoryTargetEligibility.requireSkuStatus(status));
        }
    }
}
