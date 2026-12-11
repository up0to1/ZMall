package com.hmall.item.inventory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

/** Creates and owns only a uniquely named disposable schema on the explicit test server. */
final class MysqlFixture implements AutoCloseable {
    static {
        ((ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME))
                .setLevel(ch.qos.logback.classic.Level.WARN);
    }
    private final String schema;
    private final Connection admin;
    private final String serverUrl;
    private final String password;
    final Connection db;

    static MysqlFixture open() throws SQLException {
        String url = System.getenv("ZMALL_TEST_MYSQL_URL");
        if (url == null || !url.matches("jdbc:mysql://127\\.0\\.0\\.1:33077/\\??.*")) {
            throw new IllegalStateException("Integration tests require the isolated MySQL at 127.0.0.1:33077");
        }
        String password = System.getenv("ZMALL_TEST_MYSQL_PASSWORD");
        if (password == null) throw new IllegalStateException("Test database password is required");
        return new MysqlFixture(url, password);
    }

    private MysqlFixture(String url, String password) throws SQLException {
        this.serverUrl = url;
        this.password = password;
        schema = "zmall_test_inventory_" + UUID.randomUUID().toString().replace("-", "");
        admin = DriverManager.getConnection(url, "root", password);
        try (Statement statement = admin.createStatement()) {
            statement.execute("CREATE DATABASE `" + schema + "` CHARACTER SET utf8mb4");
        }
        String separator = url.contains("?") ? "&" : "?";
        db = DriverManager.getConnection(url + separator + "allowMultiQueries=true", "root", password);
        db.setCatalog(schema);
    }

    org.springframework.jdbc.datasource.DriverManagerDataSource newDataSource() {
        int queryStart = serverUrl.indexOf('?');
        String base = queryStart < 0 ? serverUrl : serverUrl.substring(0, queryStart);
        String query = queryStart < 0 ? "" : serverUrl.substring(queryStart);
        return new org.springframework.jdbc.datasource.DriverManagerDataSource(base + schema + query, "root", password);
    }

    void seedLegacy() throws SQLException {
        execute("CREATE TABLE item (id BIGINT PRIMARY KEY, stock INT NOT NULL, status INT NOT NULL DEFAULT 1, "
                + "item_type INT DEFAULT 1, "
                + "creater BIGINT NOT NULL DEFAULT 7)");
        execute("CREATE TABLE sku (id BIGINT PRIMARY KEY, spu_id BIGINT NOT NULL, stock INT UNSIGNED NOT NULL, "
                + "status TINYINT NOT NULL DEFAULT 1, is_default TINYINT NOT NULL DEFAULT 0)");
        execute("CREATE TABLE legacy_order (id BIGINT PRIMARY KEY, sku_id BIGINT NULL)");
        execute("INSERT INTO item (id, stock, status) VALUES (1, 8, 1)");
        execute("INSERT INTO sku VALUES (101, 1, 5, 1, 1), (102, 1, 4, 1, 0)");
        execute("INSERT INTO legacy_order VALUES (900, NULL)");
    }

    void migrate() throws IOException, SQLException {
        applyMigration("001_sku_inventory.sql");
        applyMigration("006_catalog_revision.sql");
        applyMigration("013_v21_inventory_context.sql");
        applyMigration("034_item_sync_outbox.sql");
    }

    /** Explicit baseline for this fixture's seeded data only; never an application startup action. */
    void prepareCacheBaseline() throws IOException, SQLException {
        applyMigration("007_item_detail_cache.sql");
        execute("INSERT IGNORE INTO item_detail_cache_state(item_id,version_token) SELECT id,UUID() FROM item");
    }

    void applyMigration(String migration) throws IOException, SQLException {
        Path root = Path.of("").toAbsolutePath();
        while (root != null && !(Files.isDirectory(root.resolve("zmall")) && Files.isDirectory(root.resolve("db")))) {
            root = root.getParent();
        }
        if (root == null) throw new IOException("ZMall project root not found");
        String sql = Files.readString(root.resolve("db/migrations").resolve(migration), StandardCharsets.UTF_8);
        execute(sql);
    }

    void execute(String sql) throws SQLException {
        try (Statement statement = db.createStatement()) {
            boolean result = statement.execute(sql);
            while (true) {
                if (result) {
                    try (ResultSet ignored = statement.getResultSet()) { /* drain each result */ }
                } else if (statement.getUpdateCount() == -1) {
                    break;
                }
                result = statement.getMoreResults();
            }
        }
    }

    long scalar(String sql) throws SQLException {
        try (Statement statement = db.createStatement(); ResultSet row = statement.executeQuery(sql)) {
            if (!row.next()) throw new SQLException("Expected one scalar row");
            return row.getLong(1);
        }
    }

    @Override
    public void close() throws SQLException {
        db.close();
        if (!schema.matches("zmall_test_inventory_[0-9a-f]{32}")) {
            admin.close();
            throw new IllegalStateException("Refusing to clean a schema not created by this fixture");
        }
        try (Statement statement = admin.createStatement()) {
            statement.execute("DROP DATABASE `" + schema + "`");
        } finally {
            admin.close();
        }
    }
}
