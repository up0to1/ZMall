package com.hmall.trade.service;

import com.hmall.common.connector.InventoryCommandSignature;
import com.hmall.trade.config.InventoryFeignSigningConfig;
import feign.RequestTemplate;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;

class InventoryFeignSigningTest {
    private static final String KEY = "test-only-inventory-service-key-32bytes";
    @Test void commandBodyReceivesSignatureButOtherFeignRequestsDoNot() {
        var signer = new InventoryFeignSigningConfig(KEY).inventoryCommandSigner();
        var request = new RequestTemplate(); request.method("POST"); request.uri("/items/internal/inventory/commands");
        request.body("{\"operationKey\":\"order:900\"}");
        signer.apply(request);
        assertNotNull(request.headers().get("X-Inventory-Signature"));
        assertTrue(InventoryCommandSignature.verify(KEY, "POST", request.url(),
                request.headers().get("X-Inventory-Timestamp").iterator().next(),
                request.headers().get("X-Inventory-Nonce").iterator().next(), request.body(),
                request.headers().get("X-Inventory-Signature").iterator().next(), Instant.now().getEpochSecond()));
        var publicRead = new RequestTemplate(); publicRead.method("GET"); publicRead.uri("/items/1"); signer.apply(publicRead);
        assertTrue(publicRead.headers().isEmpty());
    }
}
