package com.hmall.user.authority;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JdbcSourceAuthorizationStoreTest {
    @Test
    void existingInactiveAccountIsReportedAsInactiveWithItsCurrentVersion() throws Exception {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        ObjectMapper objectMapper = new ObjectMapper();
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), eq(41L))).thenAnswer(invocation -> {
            RowMapper<?> mapper = invocation.getArgument(1);
            ResultSet row = mock(ResultSet.class);
            when(row.getInt("status")).thenReturn(0);
            when(row.getLong("authority_version")).thenReturn(12L);
            return Collections.singletonList(mapper.mapRow(row, 0));
        });

        SourceAuthorizationCheckRequest request = new SourceAuthorizationCheckRequest();
        request.setSourceInstanceId("zm-site");
        request.setSubjectUserId(41L);
        request.setResourceType("ACCOUNT");
        request.setResourceId("41");
        request.setCapability("account.access");
        request.setPurpose("authenticated_account_request");
        request.setFields(Collections.emptySet());
        SourceAuthorizationEvaluator evaluator = new SourceAuthorizationEvaluator();
        SourceAuthorizationEvaluator.Snapshot snapshot = new JdbcSourceAuthorizationStore(jdbcTemplate, objectMapper)
                .loadCurrentSnapshot(request);

        SourceAuthorizationEvaluator.Decision decision = evaluator.evaluate(
                new SourceAuthorizationEvaluator.Request("zm-site", 41L, "ACCOUNT", "41", "account.access",
                        "authenticated_account_request", Collections.emptySet(), "correlation-1"),
                snapshot, java.time.Instant.parse("2026-10-25T08:00:00Z"));

        assertEquals("ACCOUNT_INACTIVE", decision.getReasonCode());
        assertEquals(12L, decision.getAccountVersion());
    }

    @Test
    void activeStoreOwnerUsesExistingShopIdentityForStoreAuthorization() throws Exception {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        ObjectMapper objectMapper = new ObjectMapper();
        when(jdbcTemplate.query(contains("SELECT status, role, authority_version"), any(RowMapper.class), eq(41L)))
                .thenAnswer(invocation -> {
                    RowMapper<?> mapper = invocation.getArgument(1);
                    ResultSet row = mock(ResultSet.class);
                    when(row.getInt("status")).thenReturn(1);
                    when(row.getInt("role")).thenReturn(2);
                    when(row.getLong("authority_version")).thenReturn(9L);
                    return Collections.singletonList(mapper.mapRow(row, 0));
                });
        when(jdbcTemplate.query(contains("`hm-social`.`shop`"), any(RowMapper.class), eq(41L), eq(41L)))
                .thenAnswer(invocation -> {
                    RowMapper<?> mapper = invocation.getArgument(1);
                    ResultSet row = mock(ResultSet.class);
                    when(row.getString("store_id")).thenReturn("41");
                    return Collections.singletonList(mapper.mapRow(row, 0));
                });

        SourceAuthorizationCheckRequest request = new SourceAuthorizationCheckRequest();
        request.setSourceInstanceId("zm-site");
        request.setSubjectUserId(41L);
        request.setResourceType("STORE");
        request.setResourceId("41");
        request.setCapability("inventory.adjust");
        request.setPurpose("merchant_inventory_management");
        request.setFields(Collections.singleton("inventory"));
        request.setCorrelationId("correlation-owner-store");

        SourceAuthorizationEvaluator.Snapshot snapshot = new JdbcSourceAuthorizationStore(jdbcTemplate, objectMapper)
                .loadCurrentSnapshot(request);
        SourceAuthorizationEvaluator.Decision decision = new SourceAuthorizationEvaluator().evaluate(
                new SourceAuthorizationEvaluator.Request("zm-site", 41L, "STORE", "41", "inventory.adjust",
                        "merchant_inventory_management", Collections.singleton("inventory"),
                        "correlation-owner-store"), snapshot, java.time.Instant.parse("2026-10-25T08:00:00Z"));

        assertTrue(decision.isAllowed(), "the existing ZMall shop owner should retain their own-store access; reason="
                + decision.getReasonCode() + ", grants=" + snapshot.getGrants().size());
        assertEquals("41", decision.getResolvedResourceId());
        verify(jdbcTemplate).query(contains("WHERE s.id = ? AND s.user_id = ?"),
                any(RowMapper.class), eq(41L), eq(41L));

        request.setResourceId("42");
        SourceAuthorizationEvaluator.Snapshot otherStoreSnapshot =
                new JdbcSourceAuthorizationStore(jdbcTemplate, objectMapper).loadCurrentSnapshot(request);
        SourceAuthorizationEvaluator.Decision otherStoreDecision = new SourceAuthorizationEvaluator().evaluate(
                new SourceAuthorizationEvaluator.Request("zm-site", 41L, "STORE", "42", "inventory.adjust",
                        "merchant_inventory_management", Collections.singleton("inventory"),
                        "correlation-owner-store"), otherStoreSnapshot,
                java.time.Instant.parse("2026-10-25T08:00:00Z"));
        assertFalse(otherStoreDecision.isAllowed(), "an owner must not inherit access to another store");
    }

    @Test
    void activeConsumerCannotUseAnAbnormalShopRowForMerchantAuthorization() throws Exception {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        ObjectMapper objectMapper = new ObjectMapper();
        when(jdbcTemplate.query(contains("FROM `user`"), any(RowMapper.class), eq(41L)))
                .thenAnswer(invocation -> {
                    RowMapper<?> mapper = invocation.getArgument(1);
                    ResultSet row = mock(ResultSet.class);
                    when(row.getInt("status")).thenReturn(1);
                    when(row.getInt("role")).thenReturn(1);
                    when(row.getLong("authority_version")).thenReturn(9L);
                    return Collections.singletonList(mapper.mapRow(row, 0));
                });
        when(jdbcTemplate.query(contains("`hm-social`.`shop`"), any(RowMapper.class), eq(41L), eq(41L)))
                .thenAnswer(invocation -> {
                    RowMapper<?> mapper = invocation.getArgument(1);
                    ResultSet row = mock(ResultSet.class);
                    when(row.getString("store_id")).thenReturn("41");
                    return Collections.singletonList(mapper.mapRow(row, 0));
                });

        SourceAuthorizationCheckRequest request = new SourceAuthorizationCheckRequest();
        request.setSourceInstanceId("zm-site");
        request.setSubjectUserId(41L);
        request.setResourceType("STORE");
        request.setResourceId("41");
        request.setCapability("inventory.adjust");
        request.setPurpose("merchant_inventory_management");
        request.setFields(Collections.singleton("inventory"));
        request.setCorrelationId("correlation-consumer-store");

        SourceAuthorizationEvaluator.Snapshot snapshot = new JdbcSourceAuthorizationStore(jdbcTemplate, objectMapper)
                .loadCurrentSnapshot(request);
        SourceAuthorizationEvaluator.Decision decision = new SourceAuthorizationEvaluator().evaluate(
                new SourceAuthorizationEvaluator.Request("zm-site", 41L, "STORE", "41", "inventory.adjust",
                        "merchant_inventory_management", Collections.singleton("inventory"),
                        "correlation-consumer-store"), snapshot, java.time.Instant.parse("2026-10-25T08:00:00Z"));

        assertFalse(decision.isAllowed(), "shop ownership must not bypass ZMall's merchant-role requirement");
    }
}
