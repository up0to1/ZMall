package com.hmall.trade.service;

import com.hmall.api.client.PayClient;
import com.hmall.api.dto.PayOrderDTO;
import com.hmall.common.exception.BadRequestException;
import com.hmall.trade.domain.po.Order;
import com.hmall.trade.domain.po.OrderDetail;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OrderReturnPaymentEvidenceMysqlTest {
    private TradeInventoryFixture fixture;
    private OrderReturnPaymentEvidence evidence;
    private PayOrderDTO payment;
    private final AtomicInteger paymentReads = new AtomicInteger();
    private final Order order = new Order().setId(91L).setUserId(22L).setCouponId(8L)
            .setTotalFee(270).setDiscountAmount(30).setPostFee(800);

    @BeforeEach
    void setup() throws Exception {
        fixture = new TradeInventoryFixture();
        fixture.migrate("037_return_payment_basis.sql");
        fixture.jdbc.execute("CREATE TABLE `order` (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, total_fee INT NOT NULL)");
        fixture.jdbc.execute("CREATE TABLE order_detail (id BIGINT PRIMARY KEY, order_id BIGINT NOT NULL,"
                + " merchant_id BIGINT NOT NULL, num INT NOT NULL)");
        fixture.jdbc.execute("CREATE TABLE order_store_package (id BIGINT PRIMARY KEY, order_id BIGINT NOT NULL,"
                + " merchant_id BIGINT NOT NULL, paid_amount INT NOT NULL)");
        fixture.jdbc.update("INSERT INTO `order` VALUES (91,22,270)");
        fixture.jdbc.update("INSERT INTO order_detail VALUES (51,91,1,1),(52,91,2,1)");
        fixture.jdbc.update("INSERT INTO order_store_package VALUES (13,91,1,90),(14,91,2,180),(15,92,1,90)");
        payment = new PayOrderDTO();
        payment.setId(63L);
        payment.setBizOrderNo(91L);
        payment.setBizUserId(22L);
        payment.setAmount(270);
        payment.setStatus(3);
        payment.setPayType(5);
        payment.setBalanceEvidence("CONFIRMED");
        payment.setLedgerEntryId(64L);
        var pay = (PayClient) Proxy.newProxyInstance(PayClient.class.getClassLoader(), new Class<?>[]{PayClient.class},
                (proxy, method, args) -> {
                    assertEquals("queryPayOrderByBizOrderNo", method.getName());
                    assertEquals(91L, args[0]);
                    paymentReads.incrementAndGet();
                    return payment;
                });
        evidence = new OrderReturnPaymentEvidence(fixture.jdbc, new WalletOrderRefundService(pay, null));
    }

    @AfterEach
    void cleanup() throws Exception {
        if (fixture != null) fixture.close();
    }

    @Test
    void validatesSourcePackageAndPaymentButDoesNotTreatEstimatedShippingAsCharged() {
        capture(Set.of(1L, 2L));
        var confirmed = evidence.confirmedPackage(order, 13L).orElseThrow();
        assertEquals(1L, confirmed.merchantId);
        assertEquals(90L, confirmed.paidMinor);
        assertEquals(0L, confirmed.chargedFreightMinor);
        assertEquals(64L, confirmed.paymentLedgerEntryId);
        assertEquals(1, confirmed.lines.size());
        assertEquals(51L, confirmed.lines.get(0).orderDetailId);
        assertEquals(90L, confirmed.lines.get(0).goodsPaidMinor.longValue());
        assertTrue(evidence.confirmedPackage(order, 15L).isEmpty());
        fixture.jdbc.update("UPDATE order_store_package SET paid_amount=91 WHERE id=13");
        assertTrue(evidence.confirmedPackage(order, 13L).isEmpty());
        assertEquals(1, paymentReads.get());
        payment.setBizUserId(23L);
        assertThrows(BadRequestException.class, () -> evidence.confirmedPackage(order, 14L));
    }

    @Test
    void excludesMissingEvidenceIncludingZeroAmountLinesAndScopedCouponConflicts() {
        assertTrue(evidence.confirmedPackage(order, 13L).isEmpty());
        capture(Set.of(2L));
        assertEquals(2L, fixture.count("SELECT COUNT(*) FROM order_return_payment_line WHERE goods_paid_minor IS NULL"));
        assertTrue(evidence.confirmedPackage(order, 14L).isEmpty());
        fixture.jdbc.execute("DELETE FROM order_return_payment_line");
        fixture.jdbc.execute("DELETE FROM order_return_payment_basis");
        capture(Set.of(1L, 2L));
        fixture.jdbc.update("INSERT INTO order_detail VALUES (53,91,1,1)");
        assertTrue(evidence.confirmedPackage(order, 13L).isEmpty());
        assertEquals(0, paymentReads.get());
    }

    @Test
    void rollsBackBothEvidenceTablesWithTheCheckoutTransaction() {
        assertThrows(IllegalStateException.class, () -> fixture.tx.executeWithoutResult(status -> {
            evidence.captureCheckout(order, lines(), Set.of(1L, 2L));
            assertEquals(2L, fixture.count("SELECT COUNT(*) FROM order_return_payment_line"));
            throw new IllegalStateException("Checkout failed");
        }));
        assertEquals(0L, fixture.count("SELECT COUNT(*) FROM order_return_payment_basis"));
        assertEquals(0L, fixture.count("SELECT COUNT(*) FROM order_return_payment_line"));
    }

    private void capture(Set<Long> scope) {
        fixture.tx.executeWithoutResult(status -> evidence.captureCheckout(order, lines(), scope));
    }

    private static List<OrderDetail> lines() {
        return List.of(new OrderDetail().setId(51L).setOrderId(91L).setItemId(1L).setMerchantId(1L).setPrice(100).setNum(1),
                new OrderDetail().setId(52L).setOrderId(91L).setItemId(2L).setMerchantId(2L).setPrice(200).setNum(1));
    }
}
