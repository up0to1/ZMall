package com.hmall.trade.service;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class ReturnRefundAllocation {
    private ReturnRefundAllocation() {
    }

    static Quote quote(long packagePaidMinor, long chargedOriginalFreightMinor, long priorRefundMinor, List<Line> lines) {
        if (packagePaidMinor < 0 || chargedOriginalFreightMinor < 0 || chargedOriginalFreightMinor > packagePaidMinor
                || priorRefundMinor < 0 || priorRefundMinor > packagePaidMinor || lines == null || lines.isEmpty()) {
            throw new IllegalArgumentException("Incomplete package payment facts");
        }
        Set<Long> lineIds = new HashSet<>();
        long unallocated = packagePaidMinor - chargedOriginalFreightMinor;
        long priorGoods = 0;
        long currentGoods = 0;
        boolean allPreviouslyReturned = true;
        boolean allNowReturned = true;
        for (Line line : lines) {
            if (line == null || line.id <= 0 || !lineIds.add(line.id) || line.paidMinor < 0
                    || line.paidMinor > unallocated || line.purchased <= 0 || line.previousReceived < 0
                    || line.currentReceived < line.previousReceived || line.currentReceived > line.purchased) {
                throw new IllegalArgumentException("Invalid order line or return quantity");
            }
            unallocated -= line.paidMinor;
            priorGoods += cumulative(line.paidMinor, line.purchased, line.previousReceived);
            currentGoods += cumulative(line.paidMinor, line.purchased, line.currentReceived);
            allPreviouslyReturned &= line.previousReceived == line.purchased;
            allNowReturned &= line.currentReceived == line.purchased;
        }
        if (unallocated != 0 || priorGoods + (allPreviouslyReturned ? chargedOriginalFreightMinor : 0) != priorRefundMinor) {
            throw new IllegalArgumentException("Line payments or prior refunds do not match the package ledger");
        }
        return new Quote(currentGoods - priorGoods, allNowReturned && !allPreviouslyReturned ? chargedOriginalFreightMinor : 0);
    }

    private static long cumulative(long paid, int purchased, int received) {
        return paid / purchased * received + paid % purchased * received / purchased;
    }

    static final class Line {
        final long id;
        final long paidMinor;
        final int purchased;
        final int previousReceived;
        final int currentReceived;

        Line(long id, long paidMinor, int purchased, int previousReceived, int currentReceived) {
            this.id = id;
            this.paidMinor = paidMinor;
            this.purchased = purchased;
            this.previousReceived = previousReceived;
            this.currentReceived = currentReceived;
        }
    }

    static final class Quote {
        final long goodsMinor;
        final long freightMinor;
        final long totalMinor;

        Quote(long goodsMinor, long freightMinor) {
            this.goodsMinor = goodsMinor;
            this.freightMinor = freightMinor;
            this.totalMinor = Math.addExact(goodsMinor, freightMinor);
        }
    }
}
