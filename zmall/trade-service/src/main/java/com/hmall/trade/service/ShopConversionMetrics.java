package com.hmall.trade.service;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;

/** Aggregate only. Match store, buyer, product and chronology before counting distinct buyers. */
public final class ShopConversionMetrics {
    private ShopConversionMetrics() { }

    public static void append(JdbcTemplate jdbc, long merchant, Map<String, Object> result) {
        result.put("funnel", jdbc.queryForMap(
                "SELECT COUNT(DISTINCT v.buyer_key) AS viewers,"
                + "COUNT(DISTINCT CASE WHEN v.carted_at IS NOT NULL THEN v.buyer_key END) AS cartBuyers,"
                + "COUNT(DISTINCT CASE WHEN t.created IS NOT NULL THEN v.buyer_key END) AS orderingBuyers,"
                + "COUNT(DISTINCT CASE WHEN t.paid>=t.created THEN v.buyer_key END) AS payingBuyers "
                + "FROM (SELECT buyer_key,item_id,MIN(carted_at) AS carted_at FROM `hm-item`.shop_funnel "
                + "WHERE merchant_id=? AND view_day>=CURRENT_DATE - INTERVAL 29 DAY GROUP BY buyer_key,item_id) v "
                + "LEFT JOIN (SELECT d.item_id,UNHEX(SHA2(CONCAT(d.merchant_id,':',o.user_id),256)) AS buyer_key,"
                + "o.create_time AS created,o.pay_time AS paid FROM order_detail d JOIN `order` o ON o.id=d.order_id "
                + "WHERE d.merchant_id=? AND o.user_id>0 AND o.order_type=1 "
                + "AND o.create_time>=CURRENT_DATE - INTERVAL 29 DAY) t "
                + "ON t.item_id=v.item_id AND t.buyer_key=v.buyer_key AND t.created>=v.carted_at",
                merchant, merchant));

        // Aggregate received units per line first. A split receipt must never multiply the denominator.
        result.putAll(jdbc.queryForMap(
                "SELECT COALESCE(SUM(d.num),0) AS paidUnits,COALESCE(SUM(r.received),0) AS returnedUnits "
                + "FROM order_store_package p JOIN `order` o ON o.id=p.order_id "
                + "JOIN order_detail d ON d.order_id=p.order_id AND d.merchant_id=p.merchant_id "
                + "LEFT JOIN (SELECT c.package_id,l.order_detail_id,SUM(l.received_quantity) AS received "
                + "FROM order_return_case c JOIN order_return_case_line l ON l.case_id=c.id "
                + "WHERE c.merchant_id=? AND l.received_quantity>0 GROUP BY c.package_id,l.order_detail_id) r "
                + "ON r.package_id=p.id AND r.order_detail_id=d.id "
                + "WHERE p.merchant_id=? AND o.order_type=1 AND o.user_id>0 AND p.status NOT IN (1,9) "
                + "AND o.pay_time>=CURRENT_DATE - INTERVAL 29 DAY", merchant, merchant));
    }
}
