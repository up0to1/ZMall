package com.hmall.trade.service;

import com.hmall.trade.domain.po.Order;
import com.hmall.trade.domain.po.OrderDetail;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class MerchantOrderProfitTest {
    @Test
    void splitsDiscountAndShippingWithoutLosingCentsAndKeepsEachShopsOwnCost() {
        Order order = new Order().setTotalFee(149).setDiscountAmount(1);
        List<OrderDetail> details = List.of(line(22L, 50, 2, 15), line(11L, 50, 1, 20));

        MerchantOrderProfit first = MerchantOrderProfit.allocate(order, details, 5, 11);
        MerchantOrderProfit second = MerchantOrderProfit.allocate(order, details, 5, 22);

        assertEquals(50, first.getSales());
        assertEquals(99, second.getSales());
        assertEquals(0, first.getDiscount());
        assertEquals(1, second.getDiscount());
        assertEquals(1, first.getShipping());
        assertEquals(4, second.getShipping());
        assertEquals(20, first.getCost());
        assertEquals(30, second.getCost());
        assertNull(MerchantOrderProfit.allocate(order, details, 5, 33));
    }

    @Test
    void historicalTotalsStillReconcileAndAnUnknownOwnerKeepsItsOwnShare() {
        Order order = new Order().setTotalFee(81).setDiscountAmount(3);
        List<OrderDetail> details = List.of(line(22L, 25, 1, 8),
                line(null, 50, 1, 0), line(11L, 25, 1, 5));

        MerchantOrderProfit first = MerchantOrderProfit.allocate(order, details, 7, 11);
        MerchantOrderProfit second = MerchantOrderProfit.allocate(order, details, 7, 22);

        assertEquals(20, first.getSales());
        assertEquals(20, second.getSales());
        assertEquals(1, first.getShipping());
        assertEquals(2, second.getShipping());
        assertEquals(0, first.getDiscount());
        assertEquals(1, second.getDiscount());
    }

    @Test
    void keepsSingleMerchantTotalsAndSkipsMixedOrdersWithoutAnAllocationBasis() {
        Order order = new Order().setTotalFee(0).setDiscountAmount(0);
        OrderDetail own = line(11L, 0, 1, 25);
        MerchantOrderProfit profit = MerchantOrderProfit.allocate(order, List.of(own), 3, 11);
        assertEquals(25, profit.getCost());
        assertEquals(3, profit.getShipping());
        assertNull(MerchantOrderProfit.allocate(order, List.of(own, line(22L, 0, 1, 0)), 3, 11));
    }

    private OrderDetail line(Long merchant, int price, int quantity, int cost) {
        return new OrderDetail().setMerchantId(merchant).setPrice(price).setNum(quantity).setCostPrice(cost);
    }
}
