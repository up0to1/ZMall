package com.hmall.trade.service;

import com.hmall.common.connector.ConnectorAccessContext;
import com.hmall.common.connector.ConnectorCursorCodec;
import com.hmall.common.connector.GlobalCommitVerifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.util.*;

/** Pages only persisted SKU/day aggregates and reports historical attribution gaps explicitly. */
@Service
public class ConnectorSalesService {
    private static final int MAX_COMMIT_CHECKS_PER_READ = 10_000;
    private final JdbcTemplate jdbc;
    private final GlobalCommitVerifier commits;
    public ConnectorSalesService(JdbcTemplate jdbc, GlobalCommitVerifier commits) { this.jdbc = jdbc; this.commits = commits; }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 5)
    public Map<String, Object> sales(ConnectorAccessContext context, LocalDate from, LocalDate to, String cursor, int limit) {
        if (context == null || !context.allows("sales:read")) throw new SecurityException("Connector scope denied");
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        if (from == null) from = today.minusDays(29);
        if (to == null) to = today;
        if (from.isAfter(to) || from.isBefore(to.minusDays(30)) || to.isAfter(today) || limit < 1 || limit > 100) {
            throw new IllegalArgumentException("Sales window must be at most 31 days and limit 1..100");
        }
        String rangeKey = from + "\n" + to;
        List<String> xids = jdbc.query("SELECT global_xid FROM sales_line_fact WHERE merchant_id=? AND paid_at>=? AND paid_at<? AND global_xid IS NOT NULL "
                        + "UNION SELECT r.global_xid FROM sales_reversal_fact r JOIN sales_line_fact f ON f.order_detail_id=r.order_detail_id "
                        + "WHERE r.merchant_id=? AND f.paid_at>=? AND f.paid_at<? AND r.global_xid IS NOT NULL LIMIT 10001",
                (row, index) -> row.getString(1), context.getMerchantId(), TimestampValue.start(from), TimestampValue.start(to.plusDays(1)),
                context.getMerchantId(), TimestampValue.start(from), TimestampValue.start(to.plusDays(1)));
        if (xids.size() > MAX_COMMIT_CHECKS_PER_READ) throw new ConnectorSalesPendingException();
        for (String xid : xids) if (commits.status(xid) != GlobalCommitVerifier.CommitState.COMMITTED) throw new ConnectorSalesPendingException();
        long gaps = Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM `order` o JOIN order_detail d ON d.order_id=o.id "
                + "WHERE d.merchant_id=? AND o.order_type=1 AND o.pay_time>=? AND o.pay_time<? "
                + "AND NOT EXISTS (SELECT 1 FROM sales_line_fact f WHERE f.order_detail_id=d.id)", Long.class,
                context.getMerchantId(), TimestampValue.start(from), TimestampValue.start(to.plusDays(1))));
        long after = 0, highWater;
        if (cursor == null || cursor.isBlank()) {
            highWater = Objects.requireNonNull(jdbc.queryForObject("SELECT COALESCE(MAX(id),0) FROM sales_daily_aggregate "
                    + "WHERE merchant_id=? AND sales_day BETWEEN ? AND ?", Long.class, context.getMerchantId(), from, to));
        } else {
            ConnectorCursorCodec.Position position = ConnectorCursorCodec.decode(cursor, "sales", context, rangeKey);
            after = position.getAfterId(); highWater = position.getHighWaterId();
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id,item_id,sku_id,sales_day,paid_quantity,reversed_quantity,revision,updated_at "
                + "FROM sales_daily_aggregate WHERE merchant_id=? AND sales_day BETWEEN ? AND ? AND id>? AND id<=? ORDER BY id LIMIT ?",
                context.getMerchantId(), from, to, after, highWater, limit + 1);
        boolean more = rows.size() > limit;
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 0; i < Math.min(limit, rows.size()); i++) {
            Map<String, Object> row = rows.get(i), item = new LinkedHashMap<>();
            long paid = number(row.get("paid_quantity")), reversed = number(row.get("reversed_quantity"));
            item.put("external_product_id", text(row.get("item_id"))); item.put("external_sku_id", text(row.get("sku_id")));
            item.put("sales_day", row.get("sales_day")); item.put("paid_quantity", paid);
            item.put("reversed_quantity", reversed); item.put("net_paid_quantity", Math.max(0, paid - reversed));
            item.put("revision", row.get("revision")); item.put("source_updated_at", row.get("updated_at"));
            item.put("quality", gaps == 0 ? "ready" : "incomplete_history"); items.add(item);
        }
        String next = null;
        if (more && !items.isEmpty()) {
            long lastId = number(rows.get(limit - 1).get("id"));
            if (lastId < highWater) next = ConnectorCursorCodec.encode("sales", context, lastId, highWater, rangeKey);
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("items", items); response.put("next_cursor", next); response.put("watermark", Long.toString(highWater));
        response.put("from", from); response.put("to", to); response.put("observed_at", Instant.now().toString());
        response.put("store_timezone", "Asia/Shanghai"); response.put("metric_version", "paid-reversal-v1");
        response.put("coverage", gaps == 0 ? "complete" : "incomplete"); response.put("unattributed_paid_lines", gaps);
        response.put("complete", !more && gaps == 0);
        return response;
    }

    private static long number(Object value) { return value instanceof Number ? ((Number) value).longValue() : 0L; }
    private static String text(Object value) { return value == null ? null : String.valueOf(value); }

    private static final class TimestampValue {
        private static java.sql.Timestamp start(LocalDate date) { return java.sql.Timestamp.valueOf(date.atStartOfDay()); }
    }
}
