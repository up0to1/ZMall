package com.hmall.item.inventory;

/** Checks the operator's current ZMall permission for a confirmed connector write. */
@FunctionalInterface
public interface ConnectorInventorySourceAuthorizer {
    void requireCurrentPermission(Long actorUserId, long merchantId, String operationType, String correlationId);
}
