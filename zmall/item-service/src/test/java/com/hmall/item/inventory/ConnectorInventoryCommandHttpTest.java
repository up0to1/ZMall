package com.hmall.item.inventory;

import com.hmall.common.connector.ConnectorCredential;
import com.hmall.common.connector.ConnectorCredentialRegistry;
import com.hmall.common.connector.ConnectorRequestAuthenticator;
import com.hmall.item.controller.ConnectorInventoryCommandController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ConnectorInventoryCommandHttpTest {
    private static final String WRITE_KEY = "mallwork-inventory-write-key-32-bytes";
    private static final String WRITE_KEY_ID = "mallwork-store-7";
    private static final String OTHER_KEY = "other-connector-key-material-32-bytes";
    private static final String COMMAND_PATH = "/connector/v1/inventory/commands";
    private static final String OPERATION_KEY = "mallwork:receive:confirmation-1";
    private static final String CONFIRMATION_ID = "d33d9308a42f47f1987b9e6a79e3a831";
    private static final String CONFIRMATION_HASH = "a".repeat(64);

    private MysqlFixture fixture;
    private MockMvc http;
    private ConnectorCredentialRegistry credentials;
    private final Set<String> claimedNonces = new HashSet<>();

    @BeforeEach
    void setup() throws Exception {
        fixture = MysqlFixture.open();
        fixture.seedLegacy();
        fixture.migrate();
        fixture.applyMigration("006_catalog_revision.sql");
        fixture.applyMigration("013_v21_inventory_context.sql");
        fixture.prepareCacheBaseline();
        var source = new SingleConnectionDataSource(fixture.db, true);
        var jdbc = new JdbcTemplate(source);
        var commands = new InventoryCommandService(jdbc, new DataSourceTransactionManager(source));
        var sourceCommand = new ConnectorInventoryCommandService(commands, jdbc,
                (actorUserId, merchantId, operationType, correlationId) -> {
                    if (!Long.valueOf(41L).equals(actorUserId) || merchantId != 7L
                            || !List.of("RECEIVE", "ADJUST").contains(operationType)
                            || correlationId == null || correlationId.isBlank()) {
                        throw new InventoryAuthorizationException("no current source permission");
                    }
                }, merchant -> assertEquals(7L, merchant));
        credentials = new ConnectorCredentialRegistry(List.of(
                new ConnectorCredential(WRITE_KEY_ID, WRITE_KEY, 7L, "shop-7", Set.of("inventory:write")),
                new ConnectorCredential("other-store", OTHER_KEY, 7L, "shop-7", Set.of("inventory:write")),
                new ConnectorCredential("read-only", "read-only-connector-key-32-bytes-long", 7L, "shop-7",
                        Set.of("inventory:read"))));
        var authenticator = new ConnectorRequestAuthenticator(
                credentials, (keyId, nonce, expiresAt) -> claimedNonces.add(keyId + ":" + nonce),
                Clock.systemUTC());
        http = MockMvcBuilders.standaloneSetup(
                new ConnectorInventoryCommandController(authenticator, sourceCommand)).build();
    }

    @AfterEach
    void cleanup() throws Exception {
        if (fixture != null) fixture.close();
    }

    @Test
    void signedMallWorkReceiveWritesTrustedProvenanceAndCanBeReconciledByOperationKey() throws Exception {
        String command = commandJson(false);

        http.perform(signedPost(COMMAND_PATH, command, WRITE_KEY_ID, WRITE_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.operation.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.operation.receiptRef").isNotEmpty())
                .andExpect(jsonPath("$.confirmationId").value(CONFIRMATION_ID))
                .andExpect(jsonPath("$.confirmationHash").value(CONFIRMATION_HASH));
        http.perform(signedPost(COMMAND_PATH, command, WRITE_KEY_ID, WRITE_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.operation.status").value("SUCCEEDED"));

        assertEquals(7, fixture.scalar("SELECT stock FROM sku WHERE id=101"));
        assertEquals(1, fixture.scalar("SELECT COUNT(*) FROM inventory_movement"));
        assertEquals(1, fixture.scalar("SELECT COUNT(*) FROM inventory_receipt_line"));
        assertEquals(41, fixture.scalar("SELECT actor_user_id FROM inventory_operation WHERE operation_key='"
                + OPERATION_KEY + "'"));
        assertEquals(1, fixture.scalar("SELECT COUNT(*) FROM inventory_operation WHERE operation_key='"
                + OPERATION_KEY + "' AND request_origin='MALLWORK_AGENT' AND origin_client_id='"
                + WRITE_KEY_ID + "' AND confirmation_id='" + CONFIRMATION_ID + "' AND confirmation_hash='"
                + CONFIRMATION_HASH + "' AND reason_code='MALLWORK_RECEIVE' AND reason_text='补充到货'"));

        String statusPath = "/connector/v1/inventory/operations/" + OPERATION_KEY
                + "?operation_type=RECEIVE&actor_user_id=41";
        http.perform(signedGet(statusPath, WRITE_KEY_ID, WRITE_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.found").value(true))
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.payloadHash").isNotEmpty());
        http.perform(signedGet(statusPath, "other-store", OTHER_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.found").value(false));
    }

    @Test
    void connectorWithoutWriteScopeOrWithSpoofedMerchantCannotChangeStock() throws Exception {
        http.perform(signedPost(COMMAND_PATH, commandJson(false), "read-only",
                        "read-only-connector-key-32-bytes-long"))
                .andExpect(status().isForbidden());
        http.perform(signedPost(COMMAND_PATH, commandJson(true), WRITE_KEY_ID, WRITE_KEY))
                .andExpect(status().isBadRequest());
        assertEquals(5, fixture.scalar("SELECT stock FROM sku WHERE id=101"));
        assertEquals(0, fixture.scalar("SELECT COUNT(*) FROM inventory_operation"));
    }

    private String commandJson(boolean spoofMerchant) {
        return "{\"operationKey\":\"" + OPERATION_KEY + "\","
                + "\"operationType\":\"RECEIVE\","
                + (spoofMerchant ? "\"merchantId\":8," : "")
                + "\"actorUserId\":41,\"confirmationId\":\"" + CONFIRMATION_ID + "\","
                + "\"confirmationHash\":\"" + CONFIRMATION_HASH + "\","
                + "\"reasonCode\":\"MALLWORK_RECEIVE\",\"reasonText\":\"补充到货\","
                + "\"expectedRevisions\":{\"101\":0},"
                + "\"lines\":[{\"orderLineRef\":\"line-1\",\"skuId\":101,\"num\":2}]}";
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder signedPost(
            String path, String json, String keyId, String secret) {
        String timestamp = Long.toString(Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString();
        byte[] body = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return post(path).contentType(MediaType.APPLICATION_JSON).content(body)
                .header("X-Connector-Key-Id", keyId)
                .header("X-Connector-Timestamp", timestamp)
                .header("X-Connector-Nonce", nonce)
                .header("X-Connector-Signature", com.hmall.common.connector.ConnectorSignatureVerifier.sign(
                        secret, "POST", path, timestamp, nonce, body));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder signedGet(
            String path, String keyId, String secret) {
        String timestamp = Long.toString(Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString();
        return get(path)
                .header("X-Connector-Key-Id", keyId)
                .header("X-Connector-Timestamp", timestamp)
                .header("X-Connector-Nonce", nonce)
                .header("X-Connector-Signature", com.hmall.common.connector.ConnectorSignatureVerifier.sign(
                        secret, "GET", path, timestamp, nonce, new byte[0]));
    }
}
