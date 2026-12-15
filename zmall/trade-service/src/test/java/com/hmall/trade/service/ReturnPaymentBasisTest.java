package com.hmall.trade.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReturnPaymentBasisTest {
    @Test
    void freezesCumulativeCouponRoundingWithoutChangingPackageSettlement() {
        var lines = List.of(new ReturnPaymentBasis.ChargeLine(12, 2, 200, true),
                new ReturnPaymentBasis.ChargeLine(11, 1, 100, true));
        var basis = ReturnPaymentBasis.freeze(270, 30, lines, Map.of(1L, 90L, 2L, 180L));
        assertEquals(Map.of(11L, 90L, 12L, 180L), basis.orElseThrow());
    }

    @Test
    void scopedCouponCannotSilentlyMoveSettlementBetweenStores() {
        var lines = List.of(new ReturnPaymentBasis.ChargeLine(11, 1, 100, false),
                new ReturnPaymentBasis.ChargeLine(12, 2, 200, true));
        assertTrue(ReturnPaymentBasis.freeze(270, 30, lines, Map.of(1L, 90L, 2L, 180L)).isEmpty());
        assertEquals(Map.of(11L, 100L, 12L, 170L),
                ReturnPaymentBasis.freeze(270, 30, lines, Map.of(1L, 100L, 2L, 170L)).orElseThrow());
    }

    @Test
    void unprovenGrossOrHistoricalDiscountNeverProducesADetailBasis() {
        var charge = new ReturnPaymentBasis.ChargeLine(11, 1, 99, true);
        assertTrue(ReturnPaymentBasis.freeze(90, 10, List.of(charge), Map.of(1L, 90L)).isEmpty());
        assertTrue(ReturnPaymentBasis.freeze(188, 10, List.of(charge, charge), Map.of(1L, 188L)).isEmpty());
        var eligible = new ReturnPaymentBasis.ChargeLine(12, 1, 10, true);
        var excluded = new ReturnPaymentBasis.ChargeLine(13, 1, 100, false);
        assertTrue(ReturnPaymentBasis.freeze(90, 20, List.of(eligible, excluded), Map.of(1L, 90L)).isEmpty());
    }

    @Test
    void roundsCentsInStableOrderWithinTheSameMerchant() {
        var lines = List.of(new ReturnPaymentBasis.ChargeLine(13, 1, 1, true),
                new ReturnPaymentBasis.ChargeLine(11, 1, 1, true),
                new ReturnPaymentBasis.ChargeLine(12, 1, 1, true));
        assertEquals(Map.of(11L, 1L, 12L, 1L, 13L, 0L),
                ReturnPaymentBasis.freeze(2, 1, lines, Map.of(1L, 2L)).orElseThrow());
    }
}
