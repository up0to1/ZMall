package com.hmall.trade.service;

import com.hmall.trade.domain.po.Order;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LegacyStockReleaseTest {
    @Test
    void writesVerifiedQuantitiesOnceAndOnlyWithTheOrderTransaction() throws Exception {
        try (TradeInventoryFixture fixture = new TradeInventoryFixture()) {
            fixture.migrate("027_legacy_stock_release.sql");
            fixture.jdbc.execute("CREATE TABLE `order` (id BIGINT PRIMARY KEY)");
            fixture.jdbc.execute("CREATE TABLE order_detail (id BIGINT PRIMARY KEY,order_id BIGINT,"
                    + "item_id BIGINT,merchant_id BIGINT,num INT)");
            fixture.jdbc.update("INSERT INTO `order` VALUES(900)");
            fixture.jdbc.update("INSERT INTO order_detail VALUES(11,900,101,7,2),(12,900,202,8,3)");

            Order order = new Order();
            order.setId(900L);
            order.setInventoryMode("LEGACY");
            LegacyStockReleaseService releases = new LegacyStockReleaseService(fixture.jdbc);
            fixture.tx.executeWithoutResult(tx -> {
                releases.release(order, 21L, 7L);
                tx.setRollbackOnly();
            });
            assertEquals(0, fixture.count("SELECT COUNT(*) FROM legacy_stock_release"));
            fixture.tx.executeWithoutResult(tx -> releases.release(order, 21L, 7L));
            fixture.tx.executeWithoutResult(tx -> releases.release(order, 21L, 7L));
            assertEquals(1, fixture.count("SELECT COUNT(*) FROM legacy_stock_release"));
            assertEquals(2, fixture.count("SELECT quantity FROM legacy_stock_release WHERE item_id=101 AND package_id=21"));
            fixture.tx.executeWithoutResult(tx -> releases.release(order, null, null));
            assertEquals(5, fixture.count("SELECT SUM(quantity) FROM legacy_stock_release"));

            order.setInventoryMode("SKU");
            assertThrows(IllegalArgumentException.class, () ->
                    fixture.tx.executeWithoutResult(tx -> releases.release(order, null, null)));
        }
    }
}
