package com.hmall.trade.service;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SalesFactLedgerTest {
    @Test void paidFactsAndReversalsAreIdempotentAndCappedBySourceQuantity() throws Exception {
        try (TradeInventoryFixture db = new TradeInventoryFixture()) {
            db.migrate("011_sales_facts.sql");
            db.jdbc.execute("CREATE TABLE `order`(id BIGINT PRIMARY KEY,order_type INT,pay_time TIMESTAMP NULL)");
            db.jdbc.execute("CREATE TABLE order_detail(id BIGINT PRIMARY KEY,order_id BIGINT,item_id BIGINT,sku_id BIGINT,num INT,merchant_id BIGINT)");
            db.jdbc.execute("CREATE TABLE sku_order_inventory(order_id BIGINT PRIMARY KEY,deduct_payload JSON)");
            db.jdbc.update("INSERT INTO `order` VALUES(900,1,'2026-10-20 10:00:00')");
            db.jdbc.update("INSERT INTO order_detail VALUES(1,900,21,31,3,71)");
            db.jdbc.update("INSERT INTO sku_order_inventory VALUES(900,?)",
                    "{\"lines\":[{\"itemId\":21,\"skuId\":31,\"num\":3}]}");
            SalesFactLedger ledger = new SalesFactLedger(db.jdbc);
            db.tx.execute(status -> ledger.recordPayment(900));
            assertEquals(1, db.count("SELECT COUNT(*) FROM sales_line_fact"));
            assertEquals(3, db.count("SELECT paid_quantity FROM sales_daily_aggregate WHERE sku_id=31"));
            assertEquals(0, (long) db.tx.execute(status -> ledger.recordPayment(900)));
            assertEquals(1, (long) db.tx.execute(status -> ledger.reverseOrder(900,"UNSHIPPED_REFUND","recovery:900:UNSHIPPED_REFUND")));
            assertEquals(0, (long) db.tx.execute(status -> ledger.reverseOrder(900,"UNSHIPPED_REFUND","recovery:900:UNSHIPPED_REFUND")));
            assertEquals(3, db.count("SELECT reversed_quantity FROM sales_daily_aggregate WHERE sku_id=31"));
        }
    }
}
