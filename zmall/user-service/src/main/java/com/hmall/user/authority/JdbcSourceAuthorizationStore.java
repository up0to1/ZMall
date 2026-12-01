package com.hmall.user.authority;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

@Repository
public class JdbcSourceAuthorizationStore implements SourceAuthAuthenticator.SourceAuthNonceStore {
    private static final TypeReference<Set<String>> STRING_SET = new TypeReference<Set<String>>() { };
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public JdbcSourceAuthorizationStore(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    public SourceAuthorizationEvaluator.Snapshot loadCurrentSnapshot(
            SourceAuthorizationCheckRequest request) {
        List<AccountRow> accounts = jdbcTemplate.query(
                "SELECT status, role, authority_version FROM `user` WHERE id = ?",
                (rs, rowNum) -> new AccountRow(rs.getInt("status"), rs.getInt("role"),
                        rs.getLong("authority_version")),
                request.getSubjectUserId());
        if (accounts.isEmpty()) {
            return new SourceAuthorizationEvaluator.Snapshot(false, false, 0L, Collections.emptyList());
        }
        AccountRow account = accounts.get(0);
        List<SourceAuthorizationEvaluator.Grant> grants = new ArrayList<>();
        if ("STORE".equals(request.getResourceType())) {
            if (account.role == 2) {
                grants.addAll(loadOwnerGrants(request, account.version));
            }
            grants.addAll(loadDelegatedGrants(request));
        } else if ("PLATFORM".equals(request.getResourceType())) {
            grants.addAll(loadPlatformGrants(request));
        }
        return new SourceAuthorizationEvaluator.Snapshot(true, account.status == 1,
                account.version, grants);
    }

    private List<SourceAuthorizationEvaluator.Grant> loadOwnerGrants(
            SourceAuthorizationCheckRequest request, long accountVersion) {
        if (request.getSubjectUserId() == null || request.getSubjectUserId() <= 0
                || !hasText(request.getSourceInstanceId()) || !hasText(request.getCapability())
                || !hasText(request.getPurpose()) || request.getFields() == null) {
            return Collections.emptyList();
        }
        String ownerId = String.valueOf(request.getSubjectUserId());
        if (hasText(request.getResourceId()) && !ownerId.equals(request.getResourceId())) {
            return Collections.emptyList();
        }
        String sql = "SELECT CAST(s.id AS CHAR) AS store_id FROM `hm-social`.`shop` s "
                + "WHERE s.id = ? AND s.user_id = ?";
        List<String> storeIds = jdbcTemplate.query(sql,
                (rs, rowNum) -> rs.getString("store_id"), request.getSubjectUserId(), request.getSubjectUserId());
        if (storeIds.isEmpty()) {
            return Collections.emptyList();
        }
        List<SourceAuthorizationEvaluator.Grant> grants = new ArrayList<>();
        for (String storeId : storeIds) {
            grants.add(new SourceAuthorizationEvaluator.Grant(request.getSourceInstanceId(), "STORE", storeId,
                    request.getCapability(), Collections.singleton(request.getPurpose()), request.getFields(),
                    accountVersion, 1L, true, null));
        }
        return grants;
    }

    private List<SourceAuthorizationEvaluator.Grant> loadDelegatedGrants(SourceAuthorizationCheckRequest request) {
        String resourceFilter = hasText(request.getResourceId()) ? " AND d.store_id = ?" : "";
        String sql = "SELECT d.source_instance_id, d.store_id, d.capability, d.allowed_purposes, d.allowed_fields, "
                + "d.delegation_version AS assignment_version, d.policy_version, d.expires_at "
                + "FROM source_platform_operator o JOIN source_store_delegation d "
                + "ON d.operator_user_id = o.user_id WHERE o.user_id = ? AND o.status = 'ACTIVE' "
                + "AND d.source_instance_id = ? AND d.status = 'ACTIVE' AND d.expires_at > CURRENT_TIMESTAMP(6)"
                + resourceFilter;
        if (hasText(request.getResourceId())) {
            return jdbcTemplate.query(sql, grantMapper(), request.getSubjectUserId(), request.getSourceInstanceId(),
                    request.getResourceId());
        }
        return jdbcTemplate.query(sql, grantMapper(), request.getSubjectUserId(), request.getSourceInstanceId());
    }

    private List<SourceAuthorizationEvaluator.Grant> loadPlatformGrants(SourceAuthorizationCheckRequest request) {
        String resourceFilter = hasText(request.getResourceId())
                ? " AND g.source_instance_id = ?" : "";
        String sql = "SELECT g.source_instance_id, g.source_instance_id AS resource_id, g.capability, "
                + "g.allowed_purposes, g.allowed_fields, 0 AS assignment_version, g.policy_version "
                + "FROM source_platform_operator o JOIN source_platform_capability_grant g "
                + "ON g.operator_user_id = o.user_id WHERE o.user_id = ? AND o.status = 'ACTIVE' "
                + "AND g.source_instance_id = ? AND g.status = 'ACTIVE'" + resourceFilter;
        RowMapper<SourceAuthorizationEvaluator.Grant> mapper = (rs, rowNum) -> new SourceAuthorizationEvaluator.Grant(
                        rs.getString("source_instance_id"), "PLATFORM", rs.getString("resource_id"),
                        rs.getString("capability"), parseSet(rs.getString("allowed_purposes")),
                        parseSet(rs.getString("allowed_fields")), rs.getLong("assignment_version"),
                        rs.getLong("policy_version"), true, null);
        if (hasText(request.getResourceId())) {
            return jdbcTemplate.query(sql, mapper, request.getSubjectUserId(), request.getSourceInstanceId(),
                    request.getResourceId());
        }
        return jdbcTemplate.query(sql, mapper, request.getSubjectUserId(), request.getSourceInstanceId());
    }

    private RowMapper<SourceAuthorizationEvaluator.Grant> grantMapper() {
        return (rs, rowNum) -> {
            Timestamp expiry = rs.getTimestamp("expires_at");
            return new SourceAuthorizationEvaluator.Grant(rs.getString("source_instance_id"), "STORE",
                    rs.getString("store_id"), rs.getString("capability"),
                    parseSet(rs.getString("allowed_purposes")), parseSet(rs.getString("allowed_fields")),
                    rs.getLong("assignment_version"), rs.getLong("policy_version"), true,
                    expiry == null ? null : expiry.toInstant());
        };
    }

    private Set<String> parseSet(String json) {
        try {
            return objectMapper.readValue(json, STRING_SET);
        } catch (Exception e) {
            throw new IllegalStateException("Invalid source authorization scope data", e);
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    public void appendDecision(String clientId, SourceAuthorizationCheckRequest request,
                               SourceAuthorizationEvaluator.Decision decision, String decisionId,
                               Instant checkedAt) {
        String fields;
        try {
            fields = objectMapper.writeValueAsString(request.getFields());
        } catch (Exception e) {
            throw new IllegalStateException("Unable to serialize authorization projection", e);
        }
        jdbcTemplate.update("INSERT INTO source_auth_decision_audit "
                        + "(decision_id, client_id, subject_user_id, source_instance_id, resource_type, resource_id, "
                        + "resolved_resource_id, capability, purpose, requested_fields, decision, reason_code, "
                        + "account_version, assignment_version, policy_version, correlation_id, checked_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                decisionId, clientId, request.getSubjectUserId(), request.getSourceInstanceId(),
                request.getResourceType(), request.getResourceId(), decision.getResolvedResourceId(),
                request.getCapability(), request.getPurpose(), fields, decision.isAllowed() ? "ALLOW" : "DENY",
                decision.getReasonCode(), decision.getAccountVersion(), decision.getAssignmentVersion(),
                decision.getPolicyVersion(), request.getCorrelationId(), Timestamp.from(checkedAt));
    }

    @Override
    public boolean consumeOnce(String clientId, String nonce, Instant expiresAt) {
        try {
            jdbcTemplate.update("INSERT INTO source_auth_nonce (client_id, nonce, expires_at) VALUES (?, ?, ?)",
                    clientId, nonce, Timestamp.from(expiresAt));
            return true;
        } catch (DuplicateKeyException e) {
            return false;
        }
    }

    @Scheduled(fixedDelayString = "${hm.source-authority.nonce-cleanup-ms:300000}", initialDelay = 60000L)
    public void deleteExpiredNonces() {
        jdbcTemplate.update("DELETE FROM source_auth_nonce WHERE expires_at < CURRENT_TIMESTAMP(6)");
    }

    private static final class AccountRow {
        private final int status;
        private final int role;
        private final long version;
        private AccountRow(int status, int role, long version) {
            this.status = status;
            this.role = role;
            this.version = version;
        }
    }
}
