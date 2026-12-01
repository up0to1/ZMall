package com.hmall.item.inventory;

import com.hmall.common.connector.InventoryCommandSignature;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

class InventoryCommandSignatureTest {
    private static final String SECRET = "test-only-inventory-service-key-32bytes";
    private static final String PATH = "/items/internal/inventory/commands";
    private final byte[] body = "{\"operationKey\":\"order:900\"}".getBytes(StandardCharsets.UTF_8);

    @Test void signedBodyIsAcceptedOnlyWithinTimeWindow() {
        String signature = InventoryCommandSignature.sign(SECRET, "POST", PATH, "1000", "test-nonce-1", body);
        assertTrue(InventoryCommandSignature.verify(SECRET, "POST", PATH, "1000", "test-nonce-1", body, signature, 1060));
        assertFalse(InventoryCommandSignature.verify(SECRET, "POST", PATH, "1000", "test-nonce-1", body, signature, 1301));
        assertFalse(InventoryCommandSignature.verify(SECRET, "POST", PATH, "1000", "test-nonce-1", body, signature, 699));
    }

    @Test void tamperedBodyRouteAndWrongKeyAreRejected() {
        String signature = InventoryCommandSignature.sign(SECRET, "POST", PATH, "1000", "test-nonce-1", body);
        assertFalse(InventoryCommandSignature.verify(SECRET, "POST", PATH, "1000", "test-nonce-1", new byte[0], signature, 1000));
        assertFalse(InventoryCommandSignature.verify(SECRET, "PUT", PATH, "1000", "test-nonce-1", body, signature, 1000));
        assertFalse(InventoryCommandSignature.verify(SECRET + "wrong", "POST", PATH, "1000", "test-nonce-1", body, signature, 1000));
        assertFalse(InventoryCommandSignature.verify("", "POST", PATH, "1000", "test-nonce-1", body, signature, 1000));
        assertFalse(InventoryCommandSignature.verify(SECRET, "POST", PATH, "bad", "test-nonce-1", body, signature, 1000));
    }
}
