package com.hmall.user.authority;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SourceAuthorizationMigrationContractTest {
    @Test
    void deployedMigrationKeepsExistingShopOwnershipAndAvoidsDuplicateManagerTables() throws IOException {
        String sql = readProjectSql("db/migrations/012_source_authority_v21.sql");
        String executable = stripComments(sql);
        String deploymentRoutes = readProjectSql("db/version-manifest.json");

        assertTrue(executable.contains("ALTER TABLE `user`"));
        assertTrue(executable.contains("ADD COLUMN authority_version"));
        assertTrue(executable.contains("CREATE TABLE IF NOT EXISTS `source_platform_bootstrap_state`"),
                "one-time platform bootstrap needs a database-enforced concurrency guard");
        assertTrue(executable.contains("PRIMARY KEY (`bootstrap_key`)"));
        assertTrue(executable.contains("FOREIGN KEY (`user_id`)"));
        assertTrue(executable.contains("CREATE TABLE IF NOT EXISTS `source_platform_operator`"));
        assertTrue(executable.contains("CREATE TABLE IF NOT EXISTS `source_platform_capability_grant`"));
        assertTrue(executable.contains("CREATE TABLE IF NOT EXISTS `source_store_delegation`"));
        assertTrue(executable.contains("`allowed_store_ids` JSON NOT NULL"));
        assertTrue(executable.contains("JSON_TYPE(`allowed_store_ids`)='ARRAY'"));
        assertTrue(executable.contains("CREATE TABLE IF NOT EXISTS `source_auth_decision_audit`"));
        assertTrue(executable.contains("CREATE TABLE IF NOT EXISTS `source_authority_change_audit`"));
        assertTrue(executable.contains("`operator_version` BIGINT"));
        assertTrue(executable.contains("`policy_version` BIGINT"));
        assertTrue(executable.contains("`allowed_purposes` JSON NOT NULL"));
        assertTrue(executable.contains("`allowed_fields` JSON NOT NULL"));
        assertTrue(executable.contains("`active_delegation_slot` TINYINT GENERATED ALWAYS AS"));
        assertTrue(executable.contains("`actor_user_id` BIGINT NULL"));
        assertTrue(executable.contains("`target_user_id` BIGINT NOT NULL"));
        assertTrue(executable.contains("`account_version` BIGINT NOT NULL"));
        assertFalse(executable.contains("source_store_manager_assignment"));
        assertFalse(executable.contains("source_store_capability_grant"));
        assertTrue(deploymentRoutes.contains("hm-user:20261025_02_source_authority_v21"));
        assertFalse(deploymentRoutes.contains("hm-user:20261025_01_source_identity_authority"));
        assertFalse(executable.matches("(?is).*\\b(INSERT|UPDATE|DELETE|DROP|TRUNCATE|RENAME)\\s+.*"));
    }

    @Test
    void preflightContainsOnlyReadQueriesAndCoversLegacyOwnershipReferences() throws IOException {
        String sql = readProjectSql("db/preflight/source_identity_authority_read_only.sql");
        String executable = stripComments(sql);
        List<String> statements = Arrays.stream(executable.split(";"))
                .map(String::trim).filter(statement -> !statement.isEmpty()).collect(Collectors.toList());

        assertFalse(statements.isEmpty());
        assertTrue(statements.stream().allMatch(statement -> statement.matches("(?is)^SELECT\\b.*")));
        assertTrue(statements.stream().allMatch(statement -> Pattern.compile("(?is)\\bORDER\\s+BY\\b").matcher(statement).find()),
                "preflight output must be deterministic for review and comparison");
        assertTrue(executable.contains("`hm-user`.`user`"));
        assertTrue(executable.contains("`hm-social`.`shop`"));
        assertTrue(executable.contains("`hm-item`.`item`"));
        assertTrue(executable.contains("`hm-item`.`sku`"));
        assertTrue(executable.contains("`hm-trade`.`order_detail`"));
        assertTrue(executable.contains("u.status IS NULL OR u.status <> 1"),
                "NULL account status must remain unverified, never a clean candidate");
        assertTrue(executable.contains("UNVERIFIED_CANDIDATE_ONLY"));
        assertTrue(executable.contains("FROZEN_OR_UNKNOWN_ACCOUNT"));
        assertTrue(executable.contains("LEGACY_RELATIONSHIP_MISMATCH"));
        assertTrue(executable.contains("MISSING_ACCOUNT"));
        assertTrue(executable.contains("MISSING_HISTORICAL_MERCHANT"));
        assertTrue(executable.contains("ORDER_ITEM_OWNER_MISMATCH"));
        assertTrue(executable.contains("legacy_shop_user_id"));
        assertTrue(executable.contains("legacy_creator_user_id"));
        assertTrue(executable.contains("historical_merchant_id"));
        assertFalse(executable.contains("source_store_manager_assignment"),
                "preflight must never consume or create an authority assignment");
        assertFalse(executable.contains("source_store_capability_grant"));
        assertFalse(executable.matches("(?is).*\\b(INSERT|UPDATE|DELETE|DROP|TRUNCATE|RENAME|ALTER|CREATE|GRANT|REVOKE)\\s+.*"));
    }

    @Test
    void salesFactPreflightIsReadOnlyAndCoversImmutableSaleAndReversalReferences() throws IOException {
        String sql = readProjectSql("db/preflight/source_sales_identity_authority_read_only.sql");
        String executable = stripComments(sql);
        List<String> statements = Arrays.stream(executable.split(";"))
                .map(String::trim).filter(statement -> !statement.isEmpty()).collect(Collectors.toList());

        assertFalse(statements.isEmpty());
        assertTrue(statements.stream().allMatch(statement -> statement.matches("(?is)^SELECT\\b.*")));
        assertTrue(statements.stream().allMatch(statement -> Pattern.compile("(?is)\\bORDER\\s+BY\\b").matcher(statement).find()),
                "sales-fact review rows must have a stable order");
        assertTrue(executable.contains("`hm-trade`.`sales_line_fact`"));
        assertTrue(executable.contains("`hm-trade`.`sales_reversal_fact`"));
        assertTrue(executable.contains("merchant_id"));
        assertTrue(executable.contains("sku_id"));
        assertTrue(executable.contains("HISTORICAL_SALES_FACT_REQUIRES_REVIEW"));
        assertTrue(executable.contains("HISTORICAL_REVERSAL_FACT_REQUIRES_REVIEW"));
        assertTrue(executable.contains("MISSING_SOURCE_SALES_FACT"));
        assertTrue(executable.contains("REVERSAL_SOURCE_MISMATCH"));
        assertFalse(executable.matches("(?is).*\\b(INSERT|UPDATE|DELETE|DROP|TRUNCATE|RENAME|ALTER|CREATE|GRANT|REVOKE)\\s+.*"));
    }

    private String readProjectSql(String relativePath) throws IOException {
        Path moduleDirectory = Paths.get(System.getProperty("user.dir"));
        Path projectRoot = moduleDirectory.resolve("..").resolve("..").normalize();
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isRegularFile(projectRoot.resolve(relativePath)),
                "Private database fixture required: " + relativePath);
        return new String(Files.readAllBytes(projectRoot.resolve(relativePath)), StandardCharsets.UTF_8);
    }

    private String stripComments(String sql) {
        return sql.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)--.*$", "");
    }
}
