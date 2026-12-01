package com.hmall.trade.service;

import com.hmall.common.connector.ConnectorAccessContext;
import com.hmall.common.connector.GlobalCommitVerifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.junit.jupiter.api.Test;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class ConnectorSalesServiceTest {
    @Test void rejectsMissingSalesScopeBeforeSourceQuery() {
        var service = new ConnectorSalesService(null, xid -> GlobalCommitVerifier.CommitState.UNKNOWN);
        var inventoryOnly = new ConnectorAccessContext("k1", 71, "store-a", Set.of("inventory:read"));
        assertThrows(SecurityException.class, () -> service.sales(inventoryOnly, null, null, null, 10));
    }

    @Test void salesCursorCannotBeReusedForAnotherDateRange() {
        var context = new ConnectorAccessContext("k1", 71, "store-a", Set.of("sales:read"));
        var jdbc = new PageJdbc();
        var service = new ConnectorSalesService(jdbc, xid -> GlobalCommitVerifier.CommitState.COMMITTED);
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        LocalDate from = today.minusDays(4), to = today.minusDays(3);
        Map<String, Object> response = service.sales(context, from, to, null, 1);
        String cursor = (String) response.get("next_cursor");
        assertNotNull(cursor);
        assertEquals("Asia/Shanghai", response.get("store_timezone"));
        assertEquals("paid-reversal-v1", response.get("metric_version"));

        assertThrows(IllegalArgumentException.class,
                () -> service.sales(context, from.plusDays(1), to.plusDays(1), cursor, 1));
        assertEquals(1, jdbc.pageReads, "a mismatched cursor must be rejected before reading another page");

        service.sales(context, from, to, cursor, 1);
        assertEquals(2, jdbc.pageReads, "the cursor must remain usable for its original date range");
    }

    @Test void salesReadDoesNotTreatMoreThanOneHundredCommittedTransactionsAsPending() {
        var context = new ConnectorAccessContext("k1", 71, "store-a", Set.of("sales:read"));
        var jdbc = new PageJdbc(101);
        var checks = new AtomicInteger();
        var service = new ConnectorSalesService(jdbc, xid -> {
            checks.incrementAndGet();
            return GlobalCommitVerifier.CommitState.COMMITTED;
        });
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));

        assertDoesNotThrow(() -> service.sales(context, today.minusDays(4), today.minusDays(3), null, 1));
        assertEquals(101, checks.get());
    }

    private static final class PageJdbc extends JdbcTemplate {
        int pageReads;
        private final List<String> xids;

        PageJdbc() { this(0); }
        PageJdbc(int xidCount) {
            xids = IntStream.range(0, xidCount).mapToObj(index -> "xid-" + index).collect(Collectors.toList());
        }

        @SuppressWarnings("unchecked")
        @Override public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
            return (List<T>) (List<?>) xids;
        }

        @Override public <T> T queryForObject(String sql, Class<T> type, Object... args) {
            return type.cast(sql.startsWith("SELECT COUNT(*)") ? 0L : 10L);
        }

        @Override public List<Map<String, Object>> queryForList(String sql, Object... args) {
            pageReads++;
            return pageReads == 1 ? List.of(row(1L), row(2L)) : List.of(row(2L));
        }

        private static Map<String, Object> row(long id) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", id); row.put("item_id", 21L); row.put("sku_id", 31L);
            row.put("sales_day", LocalDate.of(2026, 10, 18)); row.put("paid_quantity", 3L);
            row.put("reversed_quantity", 0L); row.put("revision", 1L); row.put("updated_at", "2026-10-18 00:00:00");
            return row;
        }
    }
}
