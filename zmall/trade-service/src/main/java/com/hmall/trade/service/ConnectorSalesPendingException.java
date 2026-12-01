package com.hmall.trade.service;

public final class ConnectorSalesPendingException extends RuntimeException {
    public ConnectorSalesPendingException() { super("Sales source state is pending confirmation"); }
}
