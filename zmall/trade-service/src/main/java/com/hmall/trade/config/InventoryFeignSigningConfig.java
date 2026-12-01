package com.hmall.trade.config;

import feign.RequestInterceptor;
import com.hmall.common.connector.InventoryCommandSignature;
import java.time.Instant;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class InventoryFeignSigningConfig {
    private final String secret;
    public InventoryFeignSigningConfig(@Value("${mallwork.inventory.service-secret:}") String secret) { this.secret = secret; }
    @Bean public RequestInterceptor inventoryCommandSigner() {
        return request -> {
            if (!"POST".equals(request.method()) || !"/items/internal/inventory/commands".equals(request.url())) return;
            String timestamp = Long.toString(Instant.now().getEpochSecond());
            String nonce = UUID.randomUUID().toString();
            byte[] body = request.body() == null ? new byte[0] : request.body();
            request.header("X-Inventory-Timestamp", timestamp);
            request.header("X-Inventory-Nonce", nonce);
            request.header("X-Inventory-Signature", InventoryCommandSignature.sign(secret, request.method(),
                    request.url(), timestamp, nonce, body));
        };
    }
}
