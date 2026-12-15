package com.hmall.trade.service;

import com.hmall.trade.domain.po.Order;
import com.hmall.trade.domain.po.OrderDetail;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrderReturnPaymentEvidenceTest {
    private final RecordingJdbc database = new RecordingJdbc();
    private final OrderReturnPaymentEvidence evidence =
            new OrderReturnPaymentEvidence(database, null);

    @Test
    void capturesCheckoutAmountsButNeverStoresEstimatedPostFeeAsPaid() {
        var order = order();
        evidence.captureCheckout(order, List.of(line(51, 1, 100), line(52, 2, 200)), Set.of(1L, 2L));

        assertArrayEquals(new Object[]{91L, 8L, 270, 30, "MATCHED"}, database.header);
        var stored = database.lines;
        assertArrayEquals(new Object[]{91L, 51L, 1L, 1, 100L, true, 90L}, stored.get(0));
        assertArrayEquals(new Object[]{91L, 52L, 2L, 1, 200L, true, 180L}, stored.get(1));
    }

    @Test
    void recordsScopedCouponConflictWithoutProducingRefundableAmounts() {
        evidence.captureCheckout(order(), List.of(line(51, 1, 100), line(52, 2, 200)), Set.of(2L));

        assertArrayEquals(new Object[]{91L, 8L, 270, 30, "MANUAL_REVIEW"}, database.header);
        var stored = database.lines;
        assertArrayEquals(new Object[]{91L, 51L, 1L, 1, 100L, false, null}, stored.get(0));
        assertArrayEquals(new Object[]{91L, 52L, 2L, 1, 200L, true, null}, stored.get(1));
    }

    @Test
    void leavesOlderOrdersWithoutEvidenceIneligibleInsteadOfReconstructingIt() {
        assertTrue(evidence.confirmedPackage(order(), 13L).isEmpty());
    }

    private static final class RecordingJdbc extends JdbcTemplate {
        private Object[] header;
        private List<Object[]> lines;

        @Override
        public int update(String sql, Object... args) {
            assertTrue(sql.startsWith("INSERT INTO order_return_payment_basis"));
            assertTrue(sql.endsWith("VALUES (?,?,?,?,0,?)"));
            header = args;
            return 1;
        }

        @Override
        public int[] batchUpdate(String sql, List<Object[]> rows) {
            assertTrue(sql.startsWith("INSERT INTO order_return_payment_line"));
            lines = rows;
            return new int[rows.size()];
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
            assertTrue(sql.startsWith("SELECT"));
            assertEquals(91L, args[0]);
            return List.of();
        }
    }

    private static Order order() {
        return new Order().setId(91L).setUserId(22L).setCouponId(8L).setTotalFee(270)
                .setDiscountAmount(30).setPostFee(800);
    }

    private static OrderDetail line(long id, long merchant, int price) {
        return new OrderDetail().setId(id).setOrderId(91L).setItemId(merchant)
                .setMerchantId(merchant).setPrice(price).setNum(1);
    }
}
