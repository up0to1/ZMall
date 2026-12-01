package com.hmall.pay.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.hmall.pay.domain.po.PayOrder;
import com.hmall.pay.mapper.PayOrderMapper;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Executes the real MyBatis mapper down to JDBC preparation/binding; does not emulate a database. */
class BalancePaymentMapperContractTest {
    static final class JdbcBoundary implements AutoCloseable {
        final SqlSession session;
        final PayOrderMapper mapper;
        String sql;
        final Map<Integer, Object> bindings = new TreeMap<>();
        JdbcBoundary() throws Exception {
            DataSource source = mock(DataSource.class);
            Connection connection = mock(Connection.class);
            when(source.getConnection()).thenReturn(connection);
            when(connection.getAutoCommit()).thenReturn(true);
            when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
                sql = invocation.getArgument(0);
                PreparedStatement statement = mock(PreparedStatement.class, call -> {
                    String name = call.getMethod().getName();
                    if (name.startsWith("set") && call.getArguments().length >= 2 && call.getArgument(0) instanceof Integer) {
                        bindings.put(call.getArgument(0), name.equals("setNull") ? null : call.getArgument(1));
                    }
                    if (name.equals("getUpdateCount")) return 1;
                    return RETURNS_DEFAULTS.answer(call);
                });
                return statement;
            });
            MybatisConfiguration configuration = new MybatisConfiguration();
            configuration.setEnvironment(new Environment("jdbc-boundary", new JdbcTransactionFactory(), source));
            configuration.addMapper(PayOrderMapper.class);
            session = new MybatisSqlSessionFactoryBuilder().build(configuration).openSession(true);
            mapper = session.getMapper(PayOrderMapper.class);
        }
        String normalizedSql() { return sql.replaceAll("\\s+", " ").trim(); }
        @Override public void close() { session.close(); }
    }

    @Test void claimEmitsAtomicOwnedPendingPredicateAndBindsTheServerSnapshot() throws Exception {
        try (JdbcBoundary jdbc = new JdbcBoundary()) {
            jdbc.mapper.claimBalancePayment(700L, 41L, 1200, "balance");
            assertTrue(jdbc.normalizedSql().startsWith("UPDATE pay_order SET status=4,"));
            assertTrue(jdbc.normalizedSql().contains("WHERE id=? AND biz_user_id=? AND status=1 AND is_delete=0 AND amount=? AND pay_channel_code=?"));
            assertEquals(Arrays.asList(700L, 41L, 1200, "balance"), new ArrayList<>(jdbc.bindings.values()));
        }
    }

    @Test void timeoutReservesMissingPaymentWithoutOverwritingAnExistingRow() throws Exception {
        try (JdbcBoundary jdbc = new JdbcBoundary()) {
            jdbc.mapper.reserveExpiredOrder(700L, 900L, 701L, 41L, 1200);
            assertTrue(jdbc.normalizedSql().contains("VALUES (?, ?, ?, ?, ?, 2, 'ORDER_EXPIRED') ON DUPLICATE KEY UPDATE id=id"));
            assertEquals(Arrays.asList(700L, 900L, 701L, 41L, 1200), new ArrayList<>(jdbc.bindings.values()));
        }
    }

    @Test void timeoutAndWalletDebitCompeteForTheSamePendingState() throws Exception {
        try (JdbcBoundary jdbc = new JdbcBoundary()) {
            jdbc.mapper.closeUnclaimedPayment(900L, 41L, 1200);
            assertTrue(jdbc.normalizedSql().contains("WHERE biz_order_no=? AND biz_user_id=? AND amount=? AND status IN (0,1) AND is_delete=0"));
            assertEquals(Arrays.asList(900L, 41L, 1200), new ArrayList<>(jdbc.bindings.values()));
        }
    }

    @Test void unknownTransitionOnlyUpdatesProcessingAndPersistsAuditFields() throws Exception {
        try (JdbcBoundary jdbc = new JdbcBoundary()) {
            jdbc.mapper.transitionBalancePayment(700L, 41L, 5, "BALANCE_UNKNOWN", "结果未知", null, null);
            assertTrue(jdbc.normalizedSql().contains("WHERE id=? AND biz_user_id=? AND status IN (4,5) AND is_delete=0"));
            assertTrue(jdbc.normalizedSql().contains("ledger_entry_id=?"));
            assertEquals(Arrays.asList(5, "BALANCE_UNKNOWN", "结果未知", null, null, 5, null, 700L, 41L),
                    new ArrayList<>(jdbc.bindings.values()));
        }
    }

    @Test void onlyTheWinningReconciliationGenerationCanFinalize() throws Exception {
        try (JdbcBoundary jdbc = new JdbcBoundary()) {
            jdbc.mapper.claimEvidenceCheck(700L, 3);
            assertTrue(jdbc.normalizedSql().contains("WHERE id=? AND reconcile_attempts=?"));
            assertTrue(jdbc.normalizedSql().contains("reconcile_after<=CURRENT_TIMESTAMP"));
            assertTrue(jdbc.normalizedSql().contains("NOT IN ('BALANCE_MANUAL','BALANCE_CONFLICT')"));
            jdbc.mapper.finishEvidenceCheck(700L, 4, 3, "BALANCE_SUCCESS", "确认", 5001L);
            assertTrue(jdbc.normalizedSql().contains("id=? AND reconcile_attempts=? AND result_code='BALANCE_CHECKING'"));
        }
    }

    @Test void channelResetEmitsPendingOnlyPredicateInsteadOfAnUnconditionalOverwrite() throws Exception {
        try (JdbcBoundary jdbc = new JdbcBoundary()) {
            LocalDateTime deadline = LocalDateTime.of(2026, 10, 25, 23, 0);
            jdbc.mapper.resetPayOrderChannel(new PayOrder().setId(700L).setBizUserId(41L).setPayChannelCode("balance")
                    .setAmount(1200).setPayType(5).setPayOverTime(deadline));
            assertTrue(jdbc.normalizedSql().contains("WHERE id=? AND biz_user_id=? AND status IN (0,1) AND is_delete=0"));
            assertEquals(Arrays.asList("balance", 1200, 5, deadline, 700L, 41L), new ArrayList<>(jdbc.bindings.values()));
        }
    }
}
