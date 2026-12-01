package com.hmall.item.controller;

import com.hmall.api.dto.InventoryCommandResultDTO;
import com.hmall.api.dto.InventoryCommandDTO;
import com.hmall.common.connector.InventoryCommandSignature;
import com.hmall.common.exception.CommonException;
import com.hmall.item.inventory.InventoryCommandService;
import com.hmall.item.inventory.InventoryConflictException;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;
import javax.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Instant;

@RestController
@RequestMapping("/items/internal/inventory")
public class InventoryCommandController {
    private final InventoryCommandService commands;
    private final String secret;
    private final ObjectMapper json = new ObjectMapper()
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    public InventoryCommandController(InventoryCommandService commands,
            @Value("${mallwork.inventory.service-secret:}") String secret) {
        this.commands = commands; this.secret = secret;
        // Trade's Jackson configuration serializes Long IDs as decimal strings. Keep Integer quantities strict.
        json.coercionConfigFor(Long.class).setCoercion(CoercionInputShape.String, CoercionAction.TryConvert);
    }
    @PostMapping("/commands")
    public InventoryCommandResultDTO execute(@RequestBody byte[] body, HttpServletRequest request) {
        if (!InventoryCommandSignature.verify(secret, request.getMethod(), request.getRequestURI(),
                request.getHeader("X-Inventory-Timestamp"), request.getHeader("X-Inventory-Nonce"), body,
                request.getHeader("X-Inventory-Signature"), Instant.now().getEpochSecond())) {
            throw new CommonException("无效库存服务签名", 401);
        }
        try {
            InventoryCommandDTO command = json.readValue(body, InventoryCommandDTO.class);
            if (command == null || !("DEDUCT".equals(command.getOperationType()) || "RESTORE".equals(command.getOperationType()))) {
                throw new CommonException("交易凭据不允许此操作", 403);
            }
            return commands.execute(command);
        } catch (InventoryConflictException error) {
            throw new CommonException(error.getMessage(), 409);
        } catch (IOException | IllegalArgumentException error) {
            throw new CommonException("无效库存命令", 400);
        }
    }
}
