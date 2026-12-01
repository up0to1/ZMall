package com.hmall.user.authority;

import java.time.Instant;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

public class SourceAuthorizationDecisionResponse {
    private String decisionId;
    private String correlationId;
    private boolean allowed;
    private String reasonCode;
    private String checkedAt;
    private String sourceInstanceId;
    private String resourceType;
    private Long subjectUserId;
    private String requestedResourceId;
    private String capability;
    private String purpose;
    private Set<String> authorizedFields;
    private String resolvedResourceId;
    private long accountVersion;
    private long assignmentVersion;
    private long policyVersion;
    private String authorizationLease;

    public static SourceAuthorizationDecisionResponse from(SourceAuthorizationCheckRequest request,
                                                              SourceAuthorizationEvaluator.Decision decision,
                                                              String decisionId, Instant checkedAt) {
        SourceAuthorizationDecisionResponse response = new SourceAuthorizationDecisionResponse();
        response.decisionId = decisionId;
        response.correlationId = request.getCorrelationId();
        response.allowed = decision.isAllowed();
        response.reasonCode = decision.getReasonCode();
        response.checkedAt = checkedAt.toString();
        response.sourceInstanceId = request.getSourceInstanceId();
        response.resourceType = request.getResourceType();
        response.subjectUserId = request.getSubjectUserId();
        response.requestedResourceId = request.getResourceId();
        response.capability = request.getCapability();
        response.purpose = request.getPurpose();
        response.authorizedFields = decision.isAllowed()
                ? new HashSet<>(request.getFields() == null ? Collections.<String>emptySet() : request.getFields())
                : Collections.<String>emptySet();
        response.resolvedResourceId = decision.getResolvedResourceId();
        response.accountVersion = decision.getAccountVersion();
        response.assignmentVersion = decision.getAssignmentVersion();
        response.policyVersion = decision.getPolicyVersion();
        return response;
    }

    public String getDecisionId() { return decisionId; }
    public String getCorrelationId() { return correlationId; }
    public boolean isAllowed() { return allowed; }
    public String getReasonCode() { return reasonCode; }
    public String getCheckedAt() { return checkedAt; }
    public String getSourceInstanceId() { return sourceInstanceId; }
    public String getResourceType() { return resourceType; }
    public Long getSubjectUserId() { return subjectUserId; }
    public String getRequestedResourceId() { return requestedResourceId; }
    public String getCapability() { return capability; }
    public String getPurpose() { return purpose; }
    public Set<String> getAuthorizedFields() { return authorizedFields; }
    public String getResolvedResourceId() { return resolvedResourceId; }
    public long getAccountVersion() { return accountVersion; }
    public long getAssignmentVersion() { return assignmentVersion; }
    public long getPolicyVersion() { return policyVersion; }
    public String getAuthorizationLease() { return authorizationLease; }
    public void setAuthorizationLease(String authorizationLease) { this.authorizationLease = authorizationLease; }
}
