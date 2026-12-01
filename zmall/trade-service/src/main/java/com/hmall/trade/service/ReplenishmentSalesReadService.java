package com.hmall.trade.service;

import com.hmall.common.connector.GlobalCommitVerifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Internal SKU sales evidence for ZMall-owned replenishment calculations. */
@Service
public class ReplenishmentSalesReadService {
    private final JdbcTemplate jdbc;
    private final GlobalCommitVerifier commits;

    public ReplenishmentSalesReadService(JdbcTemplate jdbc, GlobalCommitVerifier commits) {
        this.jdbc = jdbc;
        this.commits = commits;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 5)
    public Map<String, Object> sales(long merchantId, int days) {
        if (merchantId <= 0 || days < 1 || days > 90) {
            throw new IllegalArgumentException("merchant and window are invalid");
        }
        LocalDate end = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        LocalDate start = end.minusDays(days - 1L);
        Timestamp from = Timestamp.valueOf(start.atStartOfDay());
        Timestamp until = Timestamp.valueOf(end.plusDays(1).atStartOfDay());

        List<String> xids = jdbc.query(
                "SELECT global_xid FROM sales_line_fact WHERE merchant_id=? AND paid_at>=? AND paid_at<? AND global_xid IS NOT NULL "
                        + "UNION SELECT r.global_xid FROM sales_reversal_fact r JOIN sales_line_fact f ON f.order_detail_id=r.order_detail_id "
                        + "WHERE r.merchant_id=? AND f.paid_at>=? AND f.paid_at<? AND r.global_xid IS NOT NULL LIMIT 10001",
                (row, index) -> row.getString(1), merchantId, from, until, merchantId, from, until);
        if (xids.size() > 10000) throw new IllegalStateException("sales evidence exceeds verification limit");
        for (String xid : xids) {
            if (commits.status(xid) != GlobalCommitVerifier.CommitState.COMMITTED) {
                throw new IllegalStateException("sales source state is pending");
            }
        }

        long gaps = Objects.requireNonNull(jdbc.queryForObject(
                "SELECT COUNT(*) FROM " + (char) 96 + "order" + (char) 96 + " o JOIN order_detail d ON d.order_id=o.id "
                        + "WHERE d.merchant_id=? AND o.order_type=1 AND o.pay_time>=? AND o.pay_time<? "
                        + "AND NOT EXISTS (SELECT 1 FROM sales_line_fact f WHERE f.order_detail_id=d.id)",
                Long.class, merchantId, from, until));
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT sku_id,SUM(paid_quantity) paid_quantity,SUM(reversed_quantity) reversed_quantity,"
                        + "MAX(revision) revision,MAX(updated_at) updated_at "
                        + "FROM sales_daily_aggregate WHERE merchant_id=? AND sales_day BETWEEN ? AND ? "
                        + "GROUP BY sku_id ORDER BY sku_id",
                merchantId, start, end);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            long paid = number(row.get("paid_quantity"));
            long reversed = number(row.get("reversed_quantity"));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("sku_id", text(row.get("sku_id")));
            item.put("paid_quantity", paid);
            item.put("reversed_quantity", reversed);
            item.put("net_paid_quantity", Math.max(0L, paid - reversed));
            item.put("revision", row.get("revision"));
            item.put("source_updated_at", row.get("updated_at"));
            item.put("quality", gaps == 0 ? "complete" : "incomplete_history");
            items.add(item);
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("items", items);
        response.put("from", start.toString());
        response.put("to", end.toString());
        response.put("observed_at", Instant.now().toString());
        response.put("quality", gaps == 0 ? "complete" : "incomplete_history");
        response.put("unattributed_paid_lines", gaps);
        return response;
    }

    private static long number(Object value) {
        return value instanceof Number ? ((Number) value).longValue() : 0L;
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
