package com.hmall.gateway.authorization;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

@Component
public class CurrentSourceAuthorizationClient {
    private static final String PATH = "/users/internal/source-authority/check";
    private final WebClient webClient;
    private final SourceAuthorizationProperties properties;
    private final ObjectMapper objectMapper;

    public CurrentSourceAuthorizationClient(WebClient.Builder loadBalancedWebClientBuilder,
                                             SourceAuthorizationProperties properties,
                                             ObjectMapper objectMapper) {
        this.webClient = loadBalancedWebClientBuilder.baseUrl("http://user-service").build();
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    public Mono<DecisionResponse> check(Long subjectId, SourceAuthorizationRoutePolicy.Requirement requirement,
                                        String resourceId, String correlationId) {
        if (subjectId == null || requirement == null || properties.getSharedSecret() == null
                || properties.getSharedSecret().length() < 32 || properties.getTimeoutMillis() < 1) {
            return Mono.error(new IllegalStateException("Current source authorization is not configured"));
        }
        RequestBody body = new RequestBody(properties.getInstanceId(), subjectId,
                requirement.getResourceType(), resourceId, requirement.getCapability(), requirement.getPurpose(),
                requirement.getFields(), correlationId == null ? UUID.randomUUID().toString() : correlationId);
        final byte[] payload;
        try {
            payload = objectMapper.writeValueAsBytes(body);
        } catch (Exception e) {
            return Mono.error(new IllegalStateException("Unable to serialize source authorization request", e));
        }
        String timestamp = String.valueOf(System.currentTimeMillis());
        String nonce = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().substring(0, 8);
        String signature = sign(properties.getClientId(), "POST", PATH, timestamp, nonce, payload,
                properties.getSharedSecret());

        return webClient.post().uri(PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .header("X-Source-Client-Id", properties.getClientId())
                .header("X-Source-Timestamp", timestamp)
                .header("X-Source-Nonce", nonce)
                .header("X-Source-Signature", signature)
                .bodyValue(new String(payload, StandardCharsets.UTF_8))
                .retrieve()
                .bodyToMono(DecisionResponse.class)
                .timeout(Duration.ofMillis(properties.getTimeoutMillis()));
    }

    private String sign(String clientId, String method, String path, String timestamp, String nonce,
                        byte[] payload, String secret) {
        try {
            String bodyHash = hex(java.security.MessageDigest.getInstance("SHA-256").digest(payload));
            String canonical = clientId + "\n" + method + "\n" + path + "\n" + timestamp + "\n" + nonce + "\n" + bodyHash;
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return hex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("Unable to sign source authorization request", e);
        }
    }

    private String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(String.format("%02x", value & 0xff));
        return result.toString();
    }

    public static final class DecisionResponse {
        private String decisionId;
        private String correlationId;
        private boolean allowed;
        private String reasonCode;
        private String sourceInstanceId;
        private String resourceType;
        private Long subjectUserId;
        private String requestedResourceId;
        private String capability;
        private String purpose;
        private Set<String> authorizedFields;
        private String checkedAt;
        private String resolvedResourceId;
        private long accountVersion;
        private long assignmentVersion;
        private long policyVersion;

        public String getDecisionId() { return decisionId; }
        public void setDecisionId(String decisionId) { this.decisionId = decisionId; }
        public String getCorrelationId() { return correlationId; }
        public void setCorrelationId(String correlationId) { this.correlationId = correlationId; }
        public boolean isAllowed() { return allowed; }
        public void setAllowed(boolean allowed) { this.allowed = allowed; }
        public String getReasonCode() { return reasonCode; }
        public void setReasonCode(String reasonCode) { this.reasonCode = reasonCode; }
        public String getSourceInstanceId() { return sourceInstanceId; }
        public void setSourceInstanceId(String sourceInstanceId) { this.sourceInstanceId = sourceInstanceId; }
        public String getResourceType() { return resourceType; }
        public void setResourceType(String resourceType) { this.resourceType = resourceType; }
        public Long getSubjectUserId() { return subjectUserId; }
        public void setSubjectUserId(Long subjectUserId) { this.subjectUserId = subjectUserId; }
        public String getRequestedResourceId() { return requestedResourceId; }
        public void setRequestedResourceId(String requestedResourceId) { this.requestedResourceId = requestedResourceId; }
        public String getCapability() { return capability; }
        public void setCapability(String capability) { this.capability = capability; }
        public String getPurpose() { return purpose; }
        public void setPurpose(String purpose) { this.purpose = purpose; }
        public Set<String> getAuthorizedFields() { return authorizedFields; }
        public void setAuthorizedFields(Set<String> authorizedFields) { this.authorizedFields = authorizedFields; }
        public String getCheckedAt() { return checkedAt; }
        public void setCheckedAt(String checkedAt) { this.checkedAt = checkedAt; }
        public String getResolvedResourceId() { return resolvedResourceId; }
        public void setResolvedResourceId(String resolvedResourceId) { this.resolvedResourceId = resolvedResourceId; }
        public long getAccountVersion() { return accountVersion; }
        public void setAccountVersion(long accountVersion) { this.accountVersion = accountVersion; }
        public long getAssignmentVersion() { return assignmentVersion; }
        public void setAssignmentVersion(long assignmentVersion) { this.assignmentVersion = assignmentVersion; }
        public long getPolicyVersion() { return policyVersion; }
        public void setPolicyVersion(long policyVersion) { this.policyVersion = policyVersion; }
    }

    public static final class RequestBody {
        private final String sourceInstanceId;
        private final Long subjectUserId;
        private final String resourceType;
        private final String resourceId;
        private final String capability;
        private final String purpose;
        private final Set<String> fields;
        private final String correlationId;

        public RequestBody(String sourceInstanceId, Long subjectUserId, String resourceType, String resourceId,
                           String capability, String purpose, Set<String> fields, String correlationId) {
            this.sourceInstanceId = sourceInstanceId;
            this.subjectUserId = subjectUserId;
            this.resourceType = resourceType;
            this.resourceId = resourceId;
            this.capability = capability;
            this.purpose = purpose;
            this.fields = new HashSet<>(fields == null ? Collections.<String>emptySet() : fields);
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
}
