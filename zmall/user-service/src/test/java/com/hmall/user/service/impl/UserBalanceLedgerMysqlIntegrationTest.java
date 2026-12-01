package com.hmall.user.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.hmall.api.dto.WalletRefundDTO;
import com.hmall.api.dto.WalletRechargeDTO;
import com.hmall.common.config.JwtProperties;
import com.hmall.common.config.JwtTool;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.utils.UserContext;
import com.hmall.user.domain.po.UserBalanceLedger;
import com.hmall.user.mapper.UserBalanceLedgerMapper;
import com.hmall.user.mapper.UserMapper;
import com.hmall.user.service.IUserService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Real MySQL/MyBatis/transaction integration; runs only against the dedicated disposable MySQL test port. */
@EnabledIfEnvironmentVariable(named = "ZMALL_RUN_MYSQL_WALLET_INTEGRATION", matches = "1")
class UserBalanceLedgerMysqlIntegrationTest {
    private WalletMysqlFixture fixture;
    private JdbcTemplate jdbc;
    private IUserService service;

    @BeforeEach
    void setUp() throws Exception {
        fixture = WalletMysqlFixture.open();
        fixture.createSchema();
        var source = fixture.newDataSource();
        jdbc = new JdbcTemplate(source);

        var configuration = new MybatisConfiguration();
        configuration.addMapper(UserMapper.class);
        configuration.addMapper(UserBalanceLedgerMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setConfiguration(configuration);
        factory.setDataSource(source);
        var session = new SqlSessionTemplate(factory.getObject());
        UserMapper users = session.getMapper(UserMapper.class);
        UserBalanceLedgerMapper ledger = session.getMapper(UserBalanceLedgerMapper.class);
        PasswordEncoder passwords = mock(PasswordEncoder.class);
        when(passwords.matches(anyString(), org.mockito.ArgumentMatchers.eq("stored-hash"))).thenReturn(true);
        var target = new UserServiceImpl(passwords, ledger, mock(JwtTool.class), mock(JwtProperties.class));
        ReflectionTestUtils.setField(target, "baseMapper", users);
        var proxy = new ProxyFactory(target);
        proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(source),
                new AnnotationTransactionAttributeSource()));
        service = (IUserService) proxy.getProxy();
        jdbc.update("INSERT INTO `user` (id,password,balance) VALUES (41,'stored-hash',1500)");
    }

    @AfterEach
    void tearDown() throws Exception {
        UserContext.removeUser();
        if (fixture != null) fixture.close();
    }

    @Test
    void samePaymentRetryCreatesOneDebitAndARepeatWithDifferentAmountIsRejected() {
        UserContext.setUser(41L);
        service.deductMoney("password", 500, 991L);
        service.deductMoney("password", 500, 991L);

        assertEquals(1000, jdbc.queryForObject("SELECT balance FROM `user` WHERE id=41", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM user_balance_ledger", Integer.class));
        var evidence = service.queryDebitEvidence(41L, 991L, 500);
        assertNotNull(evidence.getLedgerEntryId());
        assertTrue(evidence.getLedgerEntryId() > 0);
        assertEquals("CONFIRMED", evidence.getOutcome());
        assertThrows(BadRequestException.class, () -> service.deductMoney("password", 400, 991L));
        assertEquals(1000, jdbc.queryForObject("SELECT balance FROM `user` WHERE id=41", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM user_balance_ledger", Integer.class));
    }

    @Test
    void walletUpdateRollsBackWhenTheLedgerInsertFails() throws Exception {
        jdbc.execute("CREATE TRIGGER fail_wallet_ledger BEFORE INSERT ON user_balance_ledger FOR EACH ROW "
                + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='injected ledger write failure'");
        UserContext.setUser(41L);

        assertThrows(RuntimeException.class, () -> service.deductMoney("password", 500, 992L));

        assertEquals(1500, jdbc.queryForObject("SELECT balance FROM `user` WHERE id=41", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM user_balance_ledger", Integer.class));
    }

    @Test
    void creditsPurchaseDebitUsesStableLedgerKeyInTheSameMysqlTransaction() {
        service.debitForCreditsPurchase(41L, 500, "credits-order-42");
        service.debitForCreditsPurchase(41L, 500, "credits-order-42");

        assertEquals(1000, jdbc.queryForObject("SELECT balance FROM `user` WHERE id=41", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM user_balance_ledger", Integer.class));
        assertEquals("CREDIT_PURCHASE", jdbc.queryForObject(
                "SELECT operation_type FROM user_balance_ledger WHERE business_key='credits:credits-order-42:debit'",
                String.class));
        assertThrows(BadRequestException.class,
                () -> service.debitForCreditsPurchase(41L, 400, "credits-order-42"));
        assertEquals(1000, jdbc.queryForObject("SELECT balance FROM `user` WHERE id=41", Integer.class));
    }

    @Test
    void walletRefundReferencesOriginalDebitAndPreventsDuplicateOrExcessCredit() {
        UserContext.setUser(41L);
        service.deductMoney("password", 500, 994L);
        WalletRefundDTO refund = new WalletRefundDTO();
        refund.setUserId(41L);
        refund.setPayOrderId(994L);
        refund.setAmount(300);
        refund.setRefundKey("order:1002:partial");

        service.refundWallet(refund);
        service.refundWallet(refund);

        assertEquals(1300, jdbc.queryForObject("SELECT balance FROM `user` WHERE id=41", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM user_balance_ledger WHERE operation_type='REFUND'", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM user_balance_ledger WHERE operation_type='DEBIT'", Integer.class));
        WalletRefundDTO excess = new WalletRefundDTO();
        excess.setUserId(41L);
        excess.setPayOrderId(994L);
        excess.setAmount(201);
        excess.setRefundKey("order:1003:excess");
        assertThrows(BadRequestException.class, () -> service.refundWallet(excess));
        assertEquals(1300, jdbc.queryForObject("SELECT balance FROM `user` WHERE id=41", Integer.class));
        assertEquals(300L, jdbc.queryForObject("SELECT SUM(amount) FROM user_balance_ledger WHERE operation_type='REFUND'", Long.class));
    }

    @Test
    void simulatedRechargeUsesAnExplicitStableKeyAndAuditedLedger() {
        WalletRechargeDTO recharge = new WalletRechargeDTO();
        recharge.setAmount(500);
        recharge.setRechargeKey("topup-mysql-1");

        service.rechargeWalletForSimulation(41L, recharge);
        service.rechargeWalletForSimulation(41L, recharge);

        assertEquals(2000, jdbc.queryForObject("SELECT balance FROM `user` WHERE id=41", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM user_balance_ledger WHERE operation_type='RECHARGE'", Integer.class));
        assertEquals(500L, jdbc.queryForObject("SELECT delta FROM user_balance_ledger WHERE operation_type='RECHARGE'", Long.class));
        WalletRechargeDTO changed = new WalletRechargeDTO();
        changed.setAmount(600);
        changed.setRechargeKey("topup-mysql-1");
        assertThrows(BadRequestException.class, () -> service.rechargeWalletForSimulation(41L, changed));
        assertEquals(2000, jdbc.queryForObject("SELECT balance FROM `user` WHERE id=41", Integer.class));
    }

    @Test
    void concurrentRetryOfOnePaymentSerializesOnTheWalletRow() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?> first = workers.submit(() -> runDebit(ready, start));
            Future<?> second = workers.submit(() -> runDebit(ready, start));
            assertTrue(ready.await(5, java.util.concurrent.TimeUnit.SECONDS));
            start.countDown();
            first.get(10, java.util.concurrent.TimeUnit.SECONDS);
            second.get(10, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            start.countDown();
            workers.shutdownNow();
        }
        assertEquals(1000, jdbc.queryForObject("SELECT balance FROM `user` WHERE id=41", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM user_balance_ledger", Integer.class));
    }

    private void runDebit(CountDownLatch ready, CountDownLatch start) {
        try {
            UserContext.setUser(41L);
            ready.countDown();
            if (!start.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("start gate timeout");
            service.deductMoney("password", 500, 993L);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        } finally {
            UserContext.removeUser();
        }
    }

    private static final class WalletMysqlFixture implements AutoCloseable {
        private final String url;
        private final String password;
        private final String schema = "zmall_test_wallet_" + UUID.randomUUID().toString().replace("-", "");
        private final Connection admin;

        private WalletMysqlFixture(String url, String password) throws Exception {
            this.url = url;
            this.password = password;
            this.admin = DriverManager.getConnection(url, "root", password);
            try (Statement statement = admin.createStatement()) {
                statement.execute("CREATE DATABASE `" + schema + "` CHARACTER SET utf8mb4");
            }
        }

        static WalletMysqlFixture open() throws Exception {
            String url = System.getenv("ZMALL_TEST_MYSQL_URL");
            String password = System.getenv("ZMALL_TEST_MYSQL_PASSWORD");
            if (url == null || !url.matches("jdbc:mysql://127\\.0\\.0\\.1:33077/\\??.*") || password == null) {
                throw new IllegalStateException("Wallet integration requires the dedicated MySQL test service on 127.0.0.1:33077");
            }
            return new WalletMysqlFixture(url, password);
        }

        org.springframework.jdbc.datasource.DriverManagerDataSource newDataSource() {
            int queryStart = url.indexOf('?');
            String base = queryStart < 0 ? url : url.substring(0, queryStart);
            String query = queryStart < 0 ? "" : url.substring(queryStart);
            return new org.springframework.jdbc.datasource.DriverManagerDataSource(base + schema + query, "root", password);
        }

        void createSchema() throws Exception {
            try (Connection connection = newDataSource().getConnection(); Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE `user` (id BIGINT PRIMARY KEY,password VARCHAR(128) NOT NULL,balance INT NOT NULL)");
                statement.execute("CREATE TABLE user_balance_ledger ("
                        + "id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,user_id BIGINT NOT NULL,"
                        + "business_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,"
                        + "operation_type VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,"
                        + "pay_order_id BIGINT NULL,original_ledger_id BIGINT NULL,amount BIGINT NOT NULL,delta BIGINT NOT NULL,"
                        + "before_balance BIGINT NOT NULL,after_balance BIGINT NOT NULL,"
                        + "request_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,"
                        + "actor_user_id BIGINT NULL,correlation_id VARCHAR(128) NULL,"
                        + "created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                        + "UNIQUE KEY uk_balance_business_key(business_key),"
                        + "FOREIGN KEY fk_balance_original (original_ledger_id) REFERENCES user_balance_ledger(id),"
                        + "CHECK ((operation_type='DEBIT' AND amount>0 AND delta=-amount AND pay_order_id IS NOT NULL AND original_ledger_id IS NULL) "
                        + "OR (operation_type='CREDIT_PURCHASE' AND amount>0 AND delta=-amount AND pay_order_id IS NULL AND original_ledger_id IS NULL) "
                        + "OR (operation_type='RECHARGE' AND amount>0 AND delta=amount AND pay_order_id IS NULL AND original_ledger_id IS NULL) "
                        + "OR (operation_type='REFUND' AND amount>0 AND delta=amount AND pay_order_id IS NOT NULL AND original_ledger_id IS NOT NULL)))");
            }
        }

        @Override public void close() throws Exception {
            if (!schema.matches("zmall_test_wallet_[0-9a-f]{32}")) throw new IllegalStateException("Refusing to drop an unowned schema");
            try (Statement statement = admin.createStatement()) { statement.execute("DROP DATABASE `" + schema + "`"); }
            finally { admin.close(); }
        }
    }
}
