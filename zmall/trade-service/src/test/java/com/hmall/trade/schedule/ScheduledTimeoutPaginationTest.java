package com.hmall.trade.schedule;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.hmall.trade.domain.po.Order;
import com.hmall.trade.mapper.*;
import com.hmall.trade.service.IOrderService;
import com.hmall.trade.service.ISeckillService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ScheduledTimeoutPaginationTest {
    static Stream<Arguments> scansAndRows() {
        return Stream.of("item", "coupon", "seckill").flatMap(scan ->
                Stream.of("hundred-unconfirmed-then-unpaid", "exactly-hundred-unconfirmed", "closing-rows-must-not-skip")
                        .map(rows -> Arguments.of(scan, rows)));
    }

    // Real scheduler + query contract; mapper and the separately tested reconciliation policy are boundaries.
    @ParameterizedTest(name = "{0}: {1}") @MethodSource("scansAndRows")
    @SuppressWarnings("unchecked")
    void everyScanAdvancesPastDeferredOrdersAndKeepsAFixedDeadline(String scan, String rows) {
        MapperBuilderAssistant builder = new MapperBuilderAssistant(new MybatisConfiguration(), "pagination-fixture");
        builder.setCurrentNamespace(OrderMapper.class.getName());
        TableInfoHelper.initTableInfo(builder, Order.class);
        int size = rows.equals("exactly-hundred-unconfirmed") ? 100 : 101;
        int type = scan.equals("coupon") ? 2 : scan.equals("seckill") ? 3 : 1;
        NavigableMap<Long, Order> persisted = new TreeMap<>();
        for (long id = 1; id <= size; id++) {
            persisted.put(id, new Order().setId(id).setStatus(1).setOrderType(type)
                    .setCreateTime(LocalDateTime.now(ZoneOffset.UTC).minusHours(1)));
        }
        List<Long> cursors = new ArrayList<>();
        List<LocalDateTime> deadlines = new ArrayList<>();
        List<String> statements = new ArrayList<>();
        OrderMapper mapper = mock(OrderMapper.class);
        when(mapper.selectList(any())).thenAnswer(invocation -> {
            assertTrue(cursors.size() < 4, "the scan must make cursor progress and terminate; no infinite repeated batches");
            LambdaQueryWrapper<Order> query = invocation.getArgument(0);
            String sql = query.getSqlSegment();
            Map<String, Object> parameters = query.getParamNameValuePairs();
            Matcher cursorParameter = Pattern.compile("\\bid\\s*>\\s*#\\{ew\\.paramNameValuePairs\\.(\\w+)\\}").matcher(sql);
            Long cursor = cursorParameter.find() ? ((Number) parameters.get(cursorParameter.group(1))).longValue() : null;
            cursors.add(cursor); statements.add(sql);
            deadlines.add(parameters.values().stream().filter(LocalDateTime.class::isInstance)
                    .map(LocalDateTime.class::cast).findFirst().orElseThrow());
            return persisted.values().stream().filter(order -> order.getStatus() == 1)
                    .filter(order -> cursor == null || order.getId() > cursor)
                    .limit(100).collect(Collectors.toList());
        });
        IOrderService service = mock(IOrderService.class);
        List<Long> reconciled = new ArrayList<>();
        doAnswer(invocation -> {
            Long id = invocation.getArgument(0); reconciled.add(id);
            // First hundred model PROCESSING/UNKNOWN: they remain pending and eligible for later scans.
            // The shrinking-row case instead closes every confirmed unpaid order immediately.
            if (id == 101 || rows.equals("closing-rows-must-not-skip")) persisted.get(id).setStatus(5);
            return null;
        }).when(service).reconcileTimeoutOrder(anyLong());
        ScheduledTasks tasks = new ScheduledTasks(mapper, service, mock(CouponMapper.class), mock(SeckillItemMapper.class),
                mock(SeckillCouponMapper.class), mock(ISeckillService.class), mock(StringRedisTemplate.class));
        switch (scan) {
            case "item": tasks.cancelTimeoutOrders(); break;
            case "coupon": tasks.cancelTimeoutCouponOrders(); break;
            case "seckill": tasks.cancelTimeoutSeckillOrders(); break;
            default: fail(scan);
        }
        if (size == 101) assertEquals(5, persisted.get(101L).getStatus(), "the 101st unpaid order must not starve behind a full batch");
        assertEquals(size, reconciled.size(), "each eligible order is reconciled once in this scan");
        assertEquals(size, new HashSet<>(reconciled).size());
        assertEquals(Arrays.asList(null, 100L), cursors, "use the last scanned id, including deferred rows; never offset");
        assertEquals(2, deadlines.size());
        assertEquals(deadlines.get(0), deadlines.get(1), "one fixed timeout threshold for the entire scan");
        assertTrue(statements.stream().allMatch(sql -> sql.contains("ORDER BY id ASC") && sql.endsWith("LIMIT 100")),
                "bounded ascending id batches are the mapper query contract");
        if (!rows.equals("closing-rows-must-not-skip")) {
            assertTrue(persisted.headMap(101L).values().stream().allMatch(order -> order.getStatus() == 1), "unconfirmed payments stay pending");
        }
    }
}
