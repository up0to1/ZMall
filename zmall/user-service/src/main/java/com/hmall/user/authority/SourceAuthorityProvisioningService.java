package com.hmall.user.authority;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class SourceAuthorityProvisioningService {
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public SourceAuthorityProvisioningService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public void bootstrapInitialPlatformOperator(Long subjectUserId, String sourceInstanceId,
                                                 Set<String> capabilities, String reasonRef) {
        if (subjectUserId == null || subjectUserId <= 0 || sourceInstanceId == null
                || !sourceInstanceId.matches("[A-Za-z0-9._-]{1,96}")
                || reasonRef == null || reasonRef.trim().isEmpty() || reasonRef.length() > 128) {
            throw new IllegalArgumentException("Invalid controlled platform bootstrap input");
        }
        Map<String, SourceAuthorityBootstrapPolicy.Scope> grants = SourceAuthorityBootstrapPolicy.validate(capabilities);
        // Lock the account row so a concurrent freeze cannot race the initial grant.
        Integer status = jdbcTemplate.queryForObject(
                "SELECT status FROM `user` WHERE id = ? FOR UPDATE", Integer.class, subjectUserId);
        if (status == null || status != 1) {
            throw new IllegalStateException("Bootstrap subject must be an active source account");
        }

        // The singleton primary key serializes first-run attempts across service replicas.
        // It is committed atomically with the operator and grants below.
        try {
            int reserved = jdbcTemplate.update("INSERT INTO source_platform_bootstrap_state "
                            + "(bootstrap_key, user_id, source_instance_id, reason_ref) VALUES (1, ?, ?, ?)",
                    subjectUserId, sourceInstanceId, reasonRef);
            if (reserved != 1) {
                throw new IllegalStateException("Unable to reserve the one-time platform bootstrap");
            }
        } catch (DuplicateKeyException alreadyReserved) {
            if (isExactCompletedBootstrap(subjectUserId, sourceInstanceId, capabilities, reasonRef)) {
                return; // Safe retry after a successful first run, including concurrent replicas.
            }
            throw new IllegalStateException("Initial platform bootstrap is already reserved or completed",
                    alreadyReserved);
        }

        Set<Long> activeOperators = new HashSet<>(jdbcTemplate.query(
                "SELECT user_id FROM source_platform_operator WHERE status = 'ACTIVE'",
                (rs, rowNum) -> rs.getLong("user_id")));
        if (!activeOperators.isEmpty()) {
            throw new IllegalStateException("An active platform operator already exists; bootstrap cannot replace or expand it");
        }

        jdbcTemplate.update("INSERT INTO source_platform_operator (user_id, status, operator_version, "
                        + "granted_by_user_id, reason_ref) VALUES (?, 'ACTIVE', 1, NULL, ?)", subjectUserId, reasonRef);
        for (Map.Entry<String, SourceAuthorityBootstrapPolicy.Scope> entry : grants.entrySet()) {
            jdbcTemplate.update("INSERT INTO source_platform_capability_grant "
                            + "(operator_user_id, source_instance_id, capability, allowed_purposes, allowed_fields, "
                            + "allowed_store_ids, "
                            + "status, policy_version, granted_by_user_id, reason_ref) "
                            + "VALUES (?, ?, ?, ?, ?, ?, 'ACTIVE', 1, NULL, ?)",
                    subjectUserId, sourceInstanceId, entry.getKey(), json(entry.getValue().getPurposes()),
                    json(entry.getValue().getFields()), json(Collections.emptySet()), reasonRef);
        }
        int versionRows = jdbcTemplate.update("UPDATE `user` SET authority_version = authority_version + 1 "
                + "WHERE id = ? AND status = 1", subjectUserId);
        if (versionRows != 1) {
            throw new IllegalStateException("Bootstrap subject changed before authority version could be recorded");
        }
        jdbcTemplate.update("INSERT INTO source_authority_change_audit "
                        + "(actor_user_id, action, target_user_id, source_instance_id, reason_ref, details_json, created_at) "
                        + "VALUES (NULL, 'BOOTSTRAP_INITIAL_PLATFORM_OPERATOR', ?, ?, ?, ?, ?)",
                subjectUserId, sourceInstanceId, reasonRef, json(grants.keySet()), Timestamp.from(Instant.now()));
    }

    private boolean isExactCompletedBootstrap(Long subjectUserId, String sourceInstanceId,
                                              Set<String> capabilities, String reasonRef) {
        List<BootstrapState> states = jdbcTemplate.query(
                "SELECT user_id, source_instance_id, reason_ref FROM source_platform_bootstrap_state "
                        + "WHERE bootstrap_key = 1",
                new RowMapper<BootstrapState>() {
                    @Override
                    public BootstrapState mapRow(ResultSet rs, int rowNum) throws SQLException {
                        return new BootstrapState(rs.getLong("user_id"), rs.getString("source_instance_id"),
                                rs.getString("reason_ref"));
                    }
                });
        if (states.isEmpty()) return false;
        BootstrapState state = states.get(0);
        Set<Long> activeOperators = new HashSet<>(jdbcTemplate.query(
                "SELECT user_id FROM source_platform_operator WHERE status = 'ACTIVE'",
                (rs, rowNum) -> rs.getLong("user_id")));
        return subjectUserId.equals(state.userId)
                && sourceInstanceId.equals(state.sourceInstanceId)
                && reasonRef.equals(state.reasonRef)
                && activeOperators.equals(Collections.singleton(subjectUserId))
                && readActiveCapabilities(subjectUserId, sourceInstanceId).equals(capabilities);
    }

    private Set<String> readActiveCapabilities(Long userId, String sourceInstanceId) {
        return new HashSet<>(jdbcTemplate.query(
                "SELECT capability FROM source_platform_capability_grant WHERE operator_user_id = ? "
                        + "AND source_instance_id = ? AND status = 'ACTIVE'",
                (rs, rowNum) -> rs.getString("capability"), userId, sourceInstanceId));
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to serialize controlled authorization scope", e);
        }
    }

    private static final class BootstrapState {
        private final Long userId;
        private final String sourceInstanceId;
        private final String reasonRef;

        private BootstrapState(Long userId, String sourceInstanceId, String reasonRef) {
            this.userId = userId;
            this.sourceInstanceId = sourceInstanceId;
            this.reasonRef = reasonRef;
        }
    }
}
