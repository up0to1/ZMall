package com.hmall.trade.service;

import com.hmall.trade.domain.po.Order;
import com.hmall.trade.domain.po.OrderDetail;
import lombok.Value;

import java.math.BigInteger;
import java.time.LocalDateTime;
import java.util.List;

@Value
public class MerchantOrderProfit {
    LocalDateTime createdAt;
    long sales;
    long cost;
    long shipping;
    long discount;

    public static MerchantOrderProfit allocate(Order order, List<OrderDetail> details, long shipping, long merchantId) {
        BigInteger gross = BigInteger.ZERO;
        BigInteger owned = BigInteger.ZERO;
        BigInteger preceding = BigInteger.ZERO;
        long cost = 0;
        boolean hasOwnLines = false;
        boolean hasOtherLines = false;
        for (OrderDetail detail : details) {
            int quantity = Math.max(0, amount(detail.getNum()));
            BigInteger line = BigInteger.valueOf((long) Math.max(0, amount(detail.getPrice())) * quantity);
            gross = gross.add(line);
            Long owner = detail.getMerchantId();
            if (owner != null && owner == merchantId) {
                hasOwnLines = true;
                owned = owned.add(line);
                cost += (long) amount(detail.getCostPrice()) * quantity;
            } else {
                hasOtherLines = true;
                // Keep unattributed lines in the denominator, ordered after known merchants.
                if (owner != null && owner < merchantId) preceding = preceding.add(line);
            }
        }
        if (!hasOwnLines || (hasOtherLines && gross.signum() == 0)) return null;

        long paid = amount(order.getTotalFee());
        long discount = amount(order.getDiscountAmount());
        if (!hasOtherLines) {
            return new MerchantOrderProfit(order.getCreateTime(), paid, cost, shipping, discount);
        }
        BigInteger through = preceding.add(owned);
        long shopDiscount = portion(discount, gross, preceding, through);
        // Reconcile exactly with the item subtotal when the historical snapshot agrees with the order.
        long sales = gross.equals(BigInteger.valueOf(paid + discount))
                ? owned.longValueExact() - shopDiscount : portion(paid, gross, preceding, through);
        return new MerchantOrderProfit(order.getCreateTime(), sales, cost,
                portion(shipping, gross, preceding, through), shopDiscount);
    }

    private static long portion(long total, BigInteger gross, BigInteger from, BigInteger to) {
        BigInteger amount = BigInteger.valueOf(total);
        // Round the cumulative amounts so the last share receives any remaining cent.
        return amount.multiply(to).divide(gross).subtract(amount.multiply(from).divide(gross)).longValueExact();
    }

    private static int amount(Integer value) {
        return value == null ? 0 : value;
    }
}
