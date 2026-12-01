package com.hmall.user.authority;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

/** Pure policy evaluation: persistence adapters must provide current source-owned facts. */
@Component
public class SourceAuthorizationEvaluator {

    public Decision evaluate(Request request, Snapshot snapshot, Instant now) {
        if (request == null || snapshot == null || now == null
                || isBlank(request.getSourceInstanceId()) || request.getSubjectUserId() == null
                || request.getSubjectUserId() <= 0 || isBlank(request.getResourceType())
                || isBlank(request.getCapability()) || isBlank(request.getPurpose())
                || request.getFields() == null || isBlank(request.getCorrelationId())) {
            return deny("MALFORMED_REQUEST", null, 0L);
        }
        if (!snapshot.isAccountFound()) {
            return deny("ACCOUNT_UNKNOWN", null, 0L);
        }
        if (!snapshot.isAccountActive()) {
            return deny("ACCOUNT_INACTIVE", null, snapshot.getAccountVersion());
        }

        if ("ACCOUNT".equals(request.getResourceType())) {
            boolean ownAccountRead = "account.access".equals(request.getCapability())
                    && "authenticated_account_request".equals(request.getPurpose())
                    && request.getFields().isEmpty()
                    && String.valueOf(request.getSubjectUserId()).equals(request.getResourceId());
            return ownAccountRead
                    ? new Decision(true, "ALLOW", request.getResourceId(), snapshot.getAccountVersion(), 0L, 0L)
                    : deny("NO_EXPLICIT_GRANT", null, snapshot.getAccountVersion());
        }

        List<Grant> resourceGrants = new ArrayList<>();
        Set<String> matchingResourceIds = new HashSet<>();
        for (Grant grant : snapshot.getGrants()) {
            if (grant == null || !grant.isActive() || expired(grant, now)
                    || !request.getSourceInstanceId().equals(grant.getSourceInstanceId())
                    || !request.getResourceType().equals(grant.getResourceType())
                    || !request.getCapability().equals(grant.getCapability())
                    || isBlank(grant.getResourceId())) {
                continue;
            }
            if (request.getResourceId() == null || request.getResourceId().trim().isEmpty()
                    || request.getResourceId().equals(grant.getResourceId())) {
                resourceGrants.add(grant);
                matchingResourceIds.add(grant.getResourceId());
            }
        }

        if (resourceGrants.isEmpty()) {
            return deny("NO_EXPLICIT_GRANT", null, snapshot.getAccountVersion());
        }
        if ((request.getResourceId() == null || request.getResourceId().trim().isEmpty())
                && matchingResourceIds.size() > 1) {
            return deny("STORE_SCOPE_REQUIRED", null, snapshot.getAccountVersion());
        }

        String resolvedId = matchingResourceIds.iterator().next();
        for (Grant grant : resourceGrants) {
            if (resolvedId.equals(grant.getResourceId())
                    && grant.getPurposes() != null
                    && grant.getFields() != null
                    && (grant.getPurposes().contains("*") || grant.getPurposes().contains(request.getPurpose()))
                    && (grant.getFields().contains("*") || grant.getFields().containsAll(request.getFields()))) {
                return new Decision(true, "ALLOW", resolvedId, snapshot.getAccountVersion(),
                        grant.getAssignmentVersion(), grant.getPolicyVersion());
            }
        }
        return deny("SCOPE_MISMATCH", resolvedId, snapshot.getAccountVersion());
    }

    private static boolean expired(Grant grant, Instant now) {
        return grant.getExpiresAt() != null && !grant.getExpiresAt().isAfter(now);
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private static Decision deny(String reason, String resourceId, long accountVersion) {
        return new Decision(false, reason, resourceId, accountVersion, 0L, 0L);
    }

    public static final class Request {
        private final String sourceInstanceId;
        private final Long subjectUserId;
        private final String resourceType;
        private final String resourceId;
        private final String capability;
        private final String purpose;
        private final Set<String> fields;
        private final String correlationId;

        public Request(String sourceInstanceId, Long subjectUserId, String resourceType, String resourceId,
                       String capability, String purpose, Set<String> fields, String correlationId) {
            this.sourceInstanceId = sourceInstanceId;
            this.subjectUserId = subjectUserId;
            this.resourceType = resourceType;
            this.resourceId = resourceId;
            this.capability = capability;
            this.purpose = purpose;
            this.fields = fields;
            this.correlationId = correlationId;
        }

        public String getSourceInstanceId() { return sourceInstanceId; }
        public Long getSubjectUserId() { return subjectUserId; }
        public String getResourceType() { return resourceType; }
        public String getResourceId() { return resourceId; }
        public String getCapability() { return capability; }
        public String getPurpose() { return purpose; }
        public Set<String> getFields() { return fields; }
        public String getCorrelationId() { return correlationId; }
    }

    public static final class Snapshot {
        private final boolean accountFound;
        private final boolean accountActive;
        private final long accountVersion;
        private final List<Grant> grants;

        public Snapshot(boolean accountFound, boolean accountActive, long accountVersion, List<Grant> grants) {
            this.accountFound = accountFound;
            this.accountActive = accountActive;
            this.accountVersion = accountVersion;
            this.grants = grants;
        }

        public boolean isAccountFound() { return accountFound; }
        public boolean isAccountActive() { return accountActive; }
        public long getAccountVersion() { return accountVersion; }
        public List<Grant> getGrants() { return grants; }
    }

    public static final class Grant {
        private final String sourceInstanceId;
        private final String resourceType;
        private final String resourceId;
        private final String capability;
        private final Set<String> purposes;
        private final Set<String> fields;
        private final long assignmentVersion;
        private final long policyVersion;
        private final boolean active;
        private final Instant expiresAt;

        public Grant(String sourceInstanceId, String resourceType, String resourceId, String capability,
                     Set<String> purposes, Set<String> fields, long assignmentVersion, long policyVersion,
                     boolean active, Instant expiresAt) {
            this.sourceInstanceId = sourceInstanceId;
            this.resourceType = resourceType;
            this.resourceId = resourceId;
            this.capability = capability;
            this.purposes = purposes;
            this.fields = fields;
            this.assignmentVersion = assignmentVersion;
            this.policyVersion = policyVersion;
            this.active = active;
            this.expiresAt = expiresAt;
        }

        public String getSourceInstanceId() { return sourceInstanceId; }
        public String getResourceType() { return resourceType; }
        public String getResourceId() { return resourceId; }
        public String getCapability() { return capability; }
        public Set<String> getPurposes() { return purposes; }
        public Set<String> getFields() { return fields; }
        public long getAssignmentVersion() { return assignmentVersion; }
        public long getPolicyVersion() { return policyVersion; }
        public boolean isActive() { return active; }
        public Instant getExpiresAt() { return expiresAt; }
    }

    public static final class Decision {
        private final boolean allowed;
        private final String reasonCode;
        private final String resolvedResourceId;
        private final long accountVersion;
        private final long assignmentVersion;
        private final long policyVersion;

        public Decision(boolean allowed, String reasonCode, String resolvedResourceId, long accountVersion,
                        long assignmentVersion, long policyVersion) {
            this.allowed = allowed;
            this.reasonCode = reasonCode;
            this.resolvedResourceId = resolvedResourceId;
            this.accountVersion = accountVersion;
            this.assignmentVersion = assignmentVersion;
            this.policyVersion = policyVersion;
        }

        public boolean isAllowed() { return allowed; }
        public String getReasonCode() { return reasonCode; }
        public String getResolvedResourceId() { return resolvedResourceId; }
        public long getAccountVersion() { return accountVersion; }
        public long getAssignmentVersion() { return assignmentVersion; }
        public long getPolicyVersion() { return policyVersion; }
    }
}
