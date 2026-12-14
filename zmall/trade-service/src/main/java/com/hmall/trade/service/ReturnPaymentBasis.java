package com.hmall.trade.service;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

final class ReturnPaymentBasis {
    private ReturnPaymentBasis() {
    }

    static Optional<Map<Long, Long>> freeze(long chargedGoodsMinor, long checkoutDiscountMinor, List<ChargeLine> lines,
                                             Map<Long, Long> recordedPackageGoodsMinor) {
        if (chargedGoodsMinor < 0 || checkoutDiscountMinor < 0 || lines == null || lines.isEmpty()
                || recordedPackageGoodsMinor == null || recordedPackageGoodsMinor.isEmpty()) {
            return Optional.empty();
        }
        BigInteger gross = BigInteger.ZERO;
        BigInteger eligible = BigInteger.ZERO;
        Set<Long> identifiers = new HashSet<>();
        for (ChargeLine line : lines) {
            if (line == null || line.orderLineId <= 0 || line.merchantId <= 0 || line.grossMinor < 0
                    || !identifiers.add(line.orderLineId)) {
                return Optional.empty();
            }
            BigInteger value = BigInteger.valueOf(line.grossMinor);
            gross = gross.add(value);
            if (line.couponApplies) {
                eligible = eligible.add(value);
            }
        }
        BigInteger discount = BigInteger.valueOf(checkoutDiscountMinor);
        if (!gross.subtract(discount).equals(BigInteger.valueOf(chargedGoodsMinor)) || discount.compareTo(eligible) > 0) {
            return Optional.empty();
        }

        List<ChargeLine> ordered = new ArrayList<>(lines);
        ordered.sort(Comparator.comparingLong((ChargeLine line) -> line.merchantId).thenComparingLong(line -> line.orderLineId));
        BigInteger through = BigInteger.ZERO;
        long applied = 0;
        Map<Long, Long> byLine = new HashMap<>();
        Map<Long, Long> byMerchant = new HashMap<>();
        for (ChargeLine line : ordered) {
            long reduction = 0;
            if (checkoutDiscountMinor > 0 && line.couponApplies) {
                through = through.add(BigInteger.valueOf(line.grossMinor));
                long cumulative = discount.multiply(through).divide(eligible).longValueExact();
                reduction = cumulative - applied;
                applied = cumulative;
            }
            long paid = line.grossMinor - reduction;
            byLine.put(line.orderLineId, paid);
            byMerchant.merge(line.merchantId, paid, Math::addExact);
        }
        return byMerchant.equals(recordedPackageGoodsMinor) ? Optional.of(Map.copyOf(byLine)) : Optional.empty();
    }

    static final class ChargeLine {
        final long orderLineId;
        final long merchantId;
        final long grossMinor;
        final boolean couponApplies;

        ChargeLine(long orderLineId, long merchantId, long grossMinor, boolean couponApplies) {
            this.orderLineId = orderLineId;
            this.merchantId = merchantId;
            this.grossMinor = grossMinor;
            this.couponApplies = couponApplies;
        }
    }
}
