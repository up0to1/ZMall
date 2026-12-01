package com.hmall.item.inventory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class SignedConnectorInventorySourceAuthorizerTest {
    private static final String SECRET = "item-source-authority-test-secret-32bytes";
    private static final String PATH = "/users/internal/source-authority/check";
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void receiveDecisionUsesSignedCurrentStorePermissionAndValidatesTheEchoedScope() throws Exception {
        RestTemplate rest = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(rest);
        ConnectorSourceAuthorityProperties properties = properties();
        server.expect(requestTo("http://source-auth-test" + PATH))
                .andExpect(method(HttpMethod.POST))
                .andExpect(request -> {
                    String clientId = request.getHeaders().getFirst("X-Source-Client-Id");
                    String timestamp = request.getHeaders().getFirst("X-Source-Timestamp");
                    String nonce = request.getHeaders().getFirst("X-Source-Nonce");
                    String signature = request.getHeaders().getFirst("X-Source-Signature");
                    byte[] body = ((MockClientHttpRequest) request).getBodyAsBytes();
                    assertEquals("item-service", clientId);
                    assertEquals(64, nonce.length());
                    assertEquals(sign(clientId, timestamp, nonce, body, SECRET), signature);
                    JsonNode payload = mapper.readTree(body);
                    assertEquals("zmall-primary", payload.path("sourceInstanceId").asText());
                    assertEquals(41L, payload.path("subjectUserId").asLong());
                    assertEquals("STORE", payload.path("resourceType").asText());
                    assertEquals("7", payload.path("resourceId").asText());
                    assertEquals("inventory.receipt.record", payload.path("capability").asText());
                    assertEquals("merchant_inventory_receipt", payload.path("purpose").asText());
                    assertEquals("inventory_receipt", payload.path("fields").get(0).asText());
                    assertEquals("mallwork:receive:42", payload.path("correlationId").asText());
                })
                .andRespond(withSuccess(allowResponse("mallwork:receive:42", "7"), MediaType.APPLICATION_JSON));

        new SignedConnectorInventorySourceAuthorizer(rest, properties, mapper)
                .requireCurrentPermission(41L, 7L, "RECEIVE", "mallwork:receive:42");

        server.verify();
    }

    @Test
    void explicitSourceDenialBecomesAuthorizationFailure() {
        RestTemplate rest = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(rest);
        server.expect(requestTo("http://source-auth-test" + PATH))
                .andRespond(withSuccess("{\"allowed\":false}", MediaType.APPLICATION_JSON));

        assertThrows(InventoryAuthorizationException.class,
                () -> new SignedConnectorInventorySourceAuthorizer(rest, properties(), mapper)
                        .requireCurrentPermission(999L, 7L, "ADJUST", "mallwork:adjust:43"));

        server.verify();
    }

    @Test
    void mismatchedStoreInAnAllowResponseFailsClosedAsUnavailable() {
        RestTemplate rest = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(rest);
        server.expect(requestTo("http://source-auth-test" + PATH))
                .andRespond(withSuccess(allowResponse("mallwork:receive:44", "8"), MediaType.APPLICATION_JSON));

        assertThrows(SourceAuthorizationUnavailableException.class,
                () -> new SignedConnectorInventorySourceAuthorizer(rest, properties(), mapper)
                        .requireCurrentPermission(41L, 7L, "RECEIVE", "mallwork:receive:44"));

        server.verify();
    }

    @Test
    void leaseExpiringWhileTransactionWaitsRollsBackInsteadOfCommitting() throws Exception {
        RestTemplate rest = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(rest);
        server.expect(requestTo("http://source-auth-test" + PATH))
                .andRespond(withSuccess(allowResponse("slow-operation", "7", Instant.now().minusSeconds(3)), MediaType.APPLICATION_JSON));
        javax.sql.DataSource dataSource = org.mockito.Mockito.mock(javax.sql.DataSource.class);
        java.sql.Connection connection = org.mockito.Mockito.mock(java.sql.Connection.class);
        org.mockito.Mockito.when(dataSource.getConnection()).thenReturn(connection);
        org.mockito.Mockito.when(connection.getAutoCommit()).thenReturn(true);
        var transaction = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource));
        var authority = new SignedConnectorInventorySourceAuthorizer(rest, properties(), mapper);
        java.util.concurrent.atomic.AtomicBoolean checked = new java.util.concurrent.atomic.AtomicBoolean();
        assertThrows(SecurityException.class, () -> transaction.execute(status -> {
            authority.requireCurrentPermission(41L, 7L, "RECEIVE", "slow-operation");
            checked.set(true);
            try { Thread.sleep(2100); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException(interrupted); }
            return null;
        }));
        org.junit.jupiter.api.Assertions.assertTrue(checked.get());
        org.mockito.Mockito.verify(connection).rollback();
        org.mockito.Mockito.verify(connection, org.mockito.Mockito.never()).commit();
        server.verify();
    }

    private ConnectorSourceAuthorityProperties properties() {
        ConnectorSourceAuthorityProperties properties = new ConnectorSourceAuthorityProperties();
        properties.setClientId("item-service");
        properties.setSharedSecret(SECRET);
        properties.setSourceInstanceId("zmall-primary");
        properties.setUserServiceUrl("http://source-auth-test");
        properties.setTimeoutMillis(1000);
        return properties;
    }

    private String allowResponse(String correlationId, String resolvedStore) {
        return allowResponse(correlationId, resolvedStore, Instant.now());
    }

    private String allowResponse(String correlationId, String resolvedStore, Instant leaseCheckedAt) {
        String binding = com.hmall.common.connector.SourceAuthorizationLease.binding("zmall-primary", 41L,
                resolvedStore, "inventory.receipt.record", "merchant_inventory_receipt",
                java.util.Set.of("inventory_receipt"), correlationId, "decision-1");
        String lease = com.hmall.common.connector.SourceAuthorizationLease.issue(SECRET, binding, leaseCheckedAt);
        return "{\"decisionId\":\"decision-1\",\"correlationId\":\"" + correlationId + "\","
                + "\"allowed\":true,\"sourceInstanceId\":\"zmall-primary\",\"resourceType\":\"STORE\","
                + "\"subjectUserId\":41,\"requestedResourceId\":\"7\","
                + "\"capability\":\"inventory.receipt.record\","
                + "\"purpose\":\"merchant_inventory_receipt\","
                + "\"authorizedFields\":[\"inventory_receipt\"],"
                + "\"checkedAt\":\"" + Instant.now() + "\",\"resolvedResourceId\":\"" + resolvedStore + "\","
                + "\"accountVersion\":1,\"assignmentVersion\":1,\"policyVersion\":1,"
                + "\"authorizationLease\":\"" + lease + "\"}";
    }

    private String sign(String clientId, String timestamp, String nonce, byte[] body, String secret) {
        try {
            String bodyHash = hex(MessageDigest.getInstance("SHA-256").digest(body));
            String canonical = clientId + "\nPOST\n" + PATH + "\n" + timestamp + "\n" + nonce + "\n" + bodyHash;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return hex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception error) {
            throw new AssertionError(error);
        }
    }

    private String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return result.toString();
    }
}
