package com.hmall.trade.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.file.*;
import java.sql.*;
import java.util.UUID;

/** Owns one disposable schema; never connects to a configured application database. */
final class TradeInventoryFixture implements AutoCloseable {
    static {
        ((ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME))
                .setLevel(ch.qos.logback.classic.Level.WARN);
    }
    private final Connection admin;
    private final String schema;
    final JdbcTemplate jdbc;
    final DataSourceTransactionManager manager;
    final TransactionTemplate tx;
    TradeInventoryFixture() throws Exception {
        this(false);
    }
    TradeInventoryFixture(boolean compactHttpName) throws Exception {
        // Keep TC lock_table.row_key (resource URL + table + UUID PK) within Seata's 128-char DDL.
        String random=UUID.randomUUID().toString().replace("-", "");
        schema = compactHttpName ? "mwc_"+random.substring(0,24) : "zmall_test_trade_"+random;
        String url = System.getenv("ZMALL_TEST_MYSQL_URL");
        if (url == null || !url.matches("jdbc:mysql://127\\.0\\.0\\.1:33077/\\??.*")) {
            throw new IllegalStateException("Only the explicit test MySQL at 127.0.0.1:33077 is permitted");
        }
        String password = System.getenv("ZMALL_TEST_MYSQL_PASSWORD");
        if (password == null) throw new IllegalStateException("Test password required");
        admin = DriverManager.getConnection(url, "root", password);
        try (Statement statement = admin.createStatement()) { statement.execute("CREATE DATABASE `" + schema + "`"); }
        int question = url.indexOf('?');
        String base = question < 0 ? url : url.substring(0, question);
        String params = question < 0 ? "?" : url.substring(question) + "&";
        var ds = new DriverManagerDataSource(base + schema + params + "allowMultiQueries=true", "root", password);
        jdbc = new JdbcTemplate(ds); manager = new DataSourceTransactionManager(ds); tx = new TransactionTemplate(manager);
        jdbc.execute("CREATE TABLE test_order (id BIGINT PRIMARY KEY, status INT NOT NULL)");
        jdbc.update("INSERT INTO test_order VALUES (900, 1)");
    }
    void migrate() throws Exception {
        migrate("002_trade_inventory_recovery.sql");
        migrate("004_global_decisions.sql");
    }
    void migrate(String migration) throws Exception {
        if (!java.util.Set.of("002_trade_inventory_recovery.sql", "003_return_receipts.sql",
                "004_global_decisions.sql", "005_checkout_requests.sql", "011_sales_facts.sql",
                "025_store_packages.sql", "027_legacy_stock_release.sql", "036_order_support.sql", "037_return_payment_basis.sql",
                "038_order_return_cases.sql", "039_return_case_receipts.sql", "040_return_case_inventory.sql",
                "041_return_case_inventory_review.sql", "046_return_resolution.sql").contains(migration)) {
            throw new IllegalArgumentException("Unexpected test migration");
        }
        Path root = Path.of("").toAbsolutePath();
        while (root != null && !Files.isDirectory(root.resolve("db/migrations"))) root = root.getParent();
        if (root == null) throw new IllegalStateException("ZMall root not found");
        jdbc.execute(Files.readString(root.resolve("db/migrations").resolve(migration)));
    }
    long count(String sql) { return jdbc.queryForObject(sql, Long.class); }
    String diagnosticSchema() { return schema; }
    @Override public void close() throws Exception {
        if (!schema.matches("(?:zmall_test_trade_|mwt_)[0-9a-f]{32}|mwc_[0-9a-f]{24}")) throw new IllegalStateException("Unsafe cleanup target");
        try (Statement statement = admin.createStatement()) { statement.execute("DROP DATABASE `" + schema + "`"); }
        finally { admin.close(); }
    }
}
