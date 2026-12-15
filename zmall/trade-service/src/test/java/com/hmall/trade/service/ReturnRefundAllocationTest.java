package com.hmall.trade.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ReturnRefundAllocationTest {
    @Test
    void refundsVerifiedGoodsIncrementallyAndAddsOriginalFreightExactlyOnce() {
        var first = ReturnRefundAllocation.quote(1500, 200, 0, List.of(
                new ReturnRefundAllocation.Line(11, 999, 3, 0, 1),
                new ReturnRefundAllocation.Line(12, 301, 2, 0, 1)));
        assertEquals(483, first.goodsMinor);
        assertEquals(0, first.freightMinor);
        assertEquals(483, first.totalMinor);

        var last = ReturnRefundAllocation.quote(1500, 200, 483, List.of(
                new ReturnRefundAllocation.Line(11, 999, 3, 1, 3),
                new ReturnRefundAllocation.Line(12, 301, 2, 1, 2)));
        assertEquals(817, last.goodsMinor);
        assertEquals(200, last.freightMinor);
        assertEquals(1017, last.totalMinor);

        var alreadyCompleted = ReturnRefundAllocation.quote(1500, 200, 1500, List.of(
                new ReturnRefundAllocation.Line(11, 999, 3, 3, 3),
                new ReturnRefundAllocation.Line(12, 301, 2, 2, 2)));
        assertEquals(0, alreadyCompleted.totalMinor);
    }

    @Test
    void neverInfersAChargeOrRefundWhenRecordedEvidenceDisagrees() {
        var line = new ReturnRefundAllocation.Line(11, 99, 2, 1, 2);
        assertThrows(IllegalArgumentException.class, () -> ReturnRefundAllocation.quote(110, 10, 49, List.of(line)));
        assertThrows(IllegalArgumentException.class, () -> ReturnRefundAllocation.quote(109, 10, 50, List.of(line)));
        assertThrows(IllegalArgumentException.class, () -> ReturnRefundAllocation.quote(208, 10, 98, List.of(line, line)));
    }

    @Test
    void rejectsMissingReversedOrOverReceivedOrderLinesAndAllowsZeroPricedGoods() {
        assertThrows(IllegalArgumentException.class, () -> ReturnRefundAllocation.quote(100, 100, 0, List.of()));
        assertThrows(IllegalArgumentException.class, () -> ReturnRefundAllocation.quote(100, 0, 100,
                List.of(new ReturnRefundAllocation.Line(4, 100, 1, 1, 0))));
        assertThrows(IllegalArgumentException.class, () -> ReturnRefundAllocation.quote(100, 0, 0,
                List.of(new ReturnRefundAllocation.Line(4, 100, 1, 0, 2))));
        var free = ReturnRefundAllocation.quote(20, 20, 0, List.of(new ReturnRefundAllocation.Line(3, 0, 2, 0, 1)));
        assertEquals(0, free.totalMinor);
    }

    @Test
    void roundsFromCumulativeQuantityWithoutLosingMinorUnits() {
        var first = ReturnRefundAllocation.quote(10, 0, 0, List.of(new ReturnRefundAllocation.Line(4, 10, 3, 0, 1)));
        var next = ReturnRefundAllocation.quote(10, 0, 3, List.of(new ReturnRefundAllocation.Line(4, 10, 3, 1, 2)));
        var last = ReturnRefundAllocation.quote(10, 0, 6, List.of(new ReturnRefundAllocation.Line(4, 10, 3, 2, 3)));
        assertEquals(3, first.totalMinor);
        assertEquals(3, next.totalMinor);
        assertEquals(4, last.totalMinor);
    }
}
