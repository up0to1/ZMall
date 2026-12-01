package com.hmall.item.inventory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Calls the authoritative user-service decision endpoint before any source inventory lookup or mutation. */
@Component
public class SignedConnectorInventorySourceAuthorizer implements ConnectorInventorySourceAuthorizer {
    private static final String PATH = "/users/internal/source-authority/check";
    private final RestTemplate restTemplate;
    private final ConnectorSourceAuthorityProperties properties;
    private final ObjectMapper objectMapper;

    public SignedConnectorInventorySourceAuthorizer(RestTemplate connectorSourceAuthorityRestTemplate,
                                                     ConnectorSourceAuthorityProperties properties,
                                                     ObjectMapper objectMapper) {
        this.restTemplate = connectorSourceAuthorityRestTemplate;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @Override
    public void requireCurrentPermission(Long actorUserId, long merchantId, String operationType,
                                         String correlationId) {
        if (actorUserId == null || actorUserId <= 0 || merchantId <= 0
                || correlationId == null || !correlationId.matches("[A-Za-z0-9:_./-]{1,128}")) {
            throw new InventoryAuthorizationException("库存操作缺少有效操作者或店铺范围");
        }
        if (properties.getClientId() == null || !properties.getClientId().matches("[A-Za-z0-9._-]{1,96}")
                || properties.getSharedSecret() == null
                || properties.getSharedSecret().getBytes(StandardCharsets.UTF_8).length < 32
                || properties.getSourceInstanceId() == null
                || !properties.getSourceInstanceId().matches("[A-Za-z0-9._-]{1,96}")
                || properties.getUserServiceUrl() == null || properties.getUserServiceUrl().isBlank()
                || properties.getTimeoutMillis() < 1) {
            throw new SourceAuthorizationUnavailableException("ZMall 当前权限核验未配置");
        }

        final String capability;
        final String purpose;
        final Set<String> fields;
        if ("RECEIVE".equals(operationType)) {
            capability = "inventory.receipt.record";
            purpose = "merchant_inventory_receipt";
            fields = new LinkedHashSet<>(Arrays.asList("inventory_receipt"));
        } else if ("ADJUST".equals(operationType)) {
            capability = "inventory.adjust";
            purpose = "merchant_inventory_management";
            fields = new LinkedHashSet<>(Arrays.asList("inventory"));
        } else if ("PURCHASE_REGISTER".equals(operationType) || "PURCHASE_CANCEL".equals(operationType)) {
            capability = "inventory.adjust";
            purpose = "merchant_inventory_management";
            fields = Set.of("inventory");
        } else if ("RECEIPT_ALLOCATE".equals(operationType)) {
            capability = "inventory.receipt.record";
            purpose = "merchant_inventory_receipt";
            fields = Set.of("inventory_receipt");
        } else if ("CATALOG_READ".equals(operationType)) {
            capability = "catalog.item.read";
            purpose = "merchant_catalog_management";
            fields = Set.of("catalog_item");
        } else if ("INVENTORY_READ".equals(operationType)) {
            capability = "inventory.read";
            purpose = "merchant_inventory_management";
            fields = Set.of("inventory");
        } else if ("SALES_READ".equals(operationType)) {
            capability = "orders.analytics.read";
            purpose = "merchant_order_management";
            fields = Set.of("order_summary");
        } else {
            throw new InventoryAuthorizationException("当前授权仅覆盖收货和库存调整");
        }

        Map<String, Object> request = new LinkedHashMap<>();
        request.put("sourceInstanceId", properties.getSourceInstanceId());
        request.put("subjectUserId", actorUserId);
        request.put("resourceType", "STORE");
        request.put("resourceId", Long.toString(merchantId));
        request.put("capability", capability);
        request.put("purpose", purpose);
        request.put("fields", fields);
        request.put("correlationId", correlationId);

        final byte[] body;
        try {
            body = objectMapper.writeValueAsBytes(request);
        } catch (Exception error) {
            throw new SourceAuthorizationUnavailableException("无法构造 ZMall 权限核验请求", error);
        }
        String timestamp = Long.toString(System.currentTimeMillis());
        String nonce = UUID.randomUUID().toString().replace("-", "")
                + UUID.randomUUID().toString().replace("-", "");
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(Arrays.asList(MediaType.APPLICATION_JSON));
        headers.set("X-Source-Client-Id", properties.getClientId());
        headers.set("X-Source-Timestamp", timestamp);
        headers.set("X-Source-Nonce", nonce);
        headers.set("X-Source-Signature", sign(properties.getClientId(), timestamp, nonce, body,
                properties.getSharedSecret()));

        JsonNode decision;
        try {
            HttpEntity<byte[]> entity = new HttpEntity<>(body, headers);
            String url = trimTrailingSlash(properties.getUserServiceUrl()) + PATH;
            ResponseEntity<JsonNode> response = restTemplate.exchange(url, HttpMethod.POST, entity, JsonNode.class);
            decision = response.getBody();
        } catch (RestClientException error) {
            throw new SourceAuthorizationUnavailableException("ZMall 当前权限核验服务不可用", error);
        }
        verifyDecision(decision, actorUserId, merchantId, capability, purpose, fields, correlationId);
    }

    private void verifyDecision(JsonNode decision, Long actorUserId, long merchantId,
                                String capability, String purpose, Set<String> fields, String correlationId) {
        if (decision == null || !decision.isObject()) {
            throw new SourceAuthorizationUnavailableException("ZMall 权限核验响应无效");
        }
        if (!decision.path("allowed").asBoolean(false)) {
            throw new InventoryAuthorizationException("当前操作者无权执行该店铺的库存操作");
        }
        if (isBlank(decision.path("decisionId").asText(null))
                || !correlationId.equals(decision.path("correlationId").asText(null))
                || !properties.getSourceInstanceId().equals(decision.path("sourceInstanceId").asText(null))
                || !"STORE".equals(decision.path("resourceType").asText(null))
                || decision.path("subjectUserId").asLong(Long.MIN_VALUE) != actorUserId
                || !Long.toString(merchantId).equals(decision.path("requestedResourceId").asText(null))
                || !capability.equals(decision.path("capability").asText(null))
                || !purpose.equals(decision.path("purpose").asText(null))
                || !Long.toString(merchantId).equals(decision.path("resolvedResourceId").asText(null))
                || !sameFields(decision.path("authorizedFields"), fields)) {
            throw new SourceAuthorizationUnavailableException("ZMall 权限核验响应与本次库存操作不匹配");
        }
        final Instant checkedAt;
        try {
            checkedAt = Instant.parse(decision.path("checkedAt").asText());
        } catch (Exception malformedTimestamp) {
            throw new SourceAuthorizationUnavailableException("ZMall 权限核验时间无效", malformedTimestamp);
        }
        Instant now = Instant.now();
        if (checkedAt.isAfter(now) || checkedAt.isBefore(now.minusSeconds(5))
                || decision.path("accountVersion").asLong() <= 0
                || decision.path("assignmentVersion").asLong() <= 0
                || decision.path("policyVersion").asLong() <= 0) {
            throw new SourceAuthorizationUnavailableException("ZMall 权限核验结果已过期或版本无效");
        }
        try {
            String binding = com.hmall.common.connector.SourceAuthorizationLease.binding(
                    properties.getSourceInstanceId(), actorUserId, Long.toString(merchantId), capability,
                    purpose, fields, correlationId, decision.path("decisionId").asText());
            com.hmall.common.connector.SourceAuthorizationLease lease =
                    com.hmall.common.connector.SourceAuthorizationLease.verify(properties.getSharedSecret(),
                            decision.path("authorizationLease").asText(null), binding);
            if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
                org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                        new org.springframework.transaction.support.TransactionSynchronization() {
                            @Override
                            public void beforeCommit(boolean readOnly) { lease.requireValid(); }
                        });
            }
        } catch (SecurityException invalidLease) {
            throw new SourceAuthorizationUnavailableException("ZMall 提交授权凭证无效或过期", invalidLease);
        }
    }

    private boolean sameFields(JsonNode actual, Set<String> expected) {
        if (!actual.isArray() || actual.size() != expected.size()) return false;
        Set<String> values = new LinkedHashSet<>();
        actual.forEach(value -> values.add(value.asText()));
        return values.equals(expected);
    }

    private String sign(String clientId, String timestamp, String nonce, byte[] body, String secret) {
        try {
            String bodyHash = hex(MessageDigest.getInstance("SHA-256").digest(body));
            String canonical = clientId + "\nPOST\n" + PATH + "\n" + timestamp + "\n" + nonce + "\n" + bodyHash;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return hex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception error) {
            throw new SourceAuthorizationUnavailableException("无法签名 ZMall 权限核验请求", error);
        }
    }

    private String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return result.toString();
    }

    private String trimTrailingSlash(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') end--;
        return value.substring(0, end);
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
