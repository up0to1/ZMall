package com.hmall.item.inventory;

/** A source fact cannot be disclosed until its Seata global transaction has a positive commit proof. */
public final class ConnectorStatePendingException extends RuntimeException {
    public ConnectorStatePendingException() { super("Connector source state is pending confirmation"); }
}
