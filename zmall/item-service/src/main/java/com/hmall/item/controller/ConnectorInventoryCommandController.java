package com.hmall.item.controller;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.api.dto.InventoryCommandDTO;
import com.hmall.api.dto.InventoryCommandResultDTO;
import com.hmall.common.connector.ConnectorAccessContext;
import com.hmall.common.connector.ConnectorRequestAuthenticator;
import com.hmall.common.connector.ConnectorRequestSupport;
import com.hmall.item.inventory.ConnectorInventoryCommandService;
import com.hmall.item.inventory.InventoryAuthorizationException;
import com.hmall.item.inventory.InventoryConflictException;
import com.hmall.item.inventory.SourceAuthorizationUnavailableException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import javax.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;

/** Signed source-side write and idempotency lookup for explicitly confirmed Mall Work inventory commands. */
@RestController
@RequestMapping("/connector/v1")
public class ConnectorInventoryCommandController {
    private final ConnectorRequestAuthenticator authenticator;
    private final ConnectorInventoryCommandService commands;
    private final ObjectMapper json = new ObjectMapper()
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    public ConnectorInventoryCommandController(ConnectorRequestAuthenticator authenticator,
                                               ConnectorInventoryCommandService commands) {
        this.authenticator = authenticator;
        this.commands = commands;
    }

    @PostMapping(value = "/inventory/commands", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> execute(
            @RequestHeader(value = "X-Connector-Key-Id", required = false) String keyId,
            @RequestHeader(value = "X-Connector-Timestamp", required = false) String timestamp,
            @RequestHeader(value = "X-Connector-Nonce", required = false) String nonce,
            @RequestHeader(value = "X-Connector-Signature", required = false) String signature,
            @RequestBody byte[] rawBody,
            HttpServletRequest request) {
        if (rawBody == null || rawBody.length == 0 || rawBody.length > 64 * 1024) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无效库存命令");
        }
        ConnectorAccessContext access = authenticate(request, keyId, timestamp, nonce, signature,
                rawBody, "inventory:write");
        try {
            InventoryCommandDTO command = json.readValue(rawBody, InventoryCommandDTO.class);
            InventoryCommandResultDTO result = commands.execute(access, command);
            return Map.of(
                    "operation", result,
                    "confirmationId", command.getConfirmationId(),
                    "confirmationHash", command.getConfirmationHash());
        } catch (SourceAuthorizationUnavailableException error) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "ZMall 当前权限暂不可核验");
        } catch (InventoryConflictException error) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, error.getMessage());
        } catch (InventoryAuthorizationException error) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权修改该商家的库存");
        } catch (IOException | IllegalArgumentException error) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无效库存命令");
        }
    }

    @GetMapping(value = "/inventory/operations/{operationKey}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> status(
            @RequestHeader(value = "X-Connector-Key-Id", required = false) String keyId,
            @RequestHeader(value = "X-Connector-Timestamp", required = false) String timestamp,
            @RequestHeader(value = "X-Connector-Nonce", required = false) String nonce,
            @RequestHeader(value = "X-Connector-Signature", required = false) String signature,
            @PathVariable String operationKey,
            @RequestParam("operation_type") String operationType,
            @RequestParam("actor_user_id") Long actorUserId,
            HttpServletRequest request) {
        ConnectorAccessContext access = authenticate(request, keyId, timestamp, nonce, signature,
                new byte[0], "inventory:write");
        return commands.status(access, operationKey, operationType, actorUserId);
    }

    private ConnectorAccessContext authenticate(HttpServletRequest request, String keyId,
            String timestamp, String nonce, String signature, byte[] body, String scope) {
        String query = request.getQueryString();
        String target = request.getRequestURI() + (query == null ? "" : "?" + query);
        try {
            return ConnectorRequestSupport.authenticate(authenticator, keyId, request.getMethod(), target,
                    timestamp, nonce, body, signature, scope);
        } catch (ConnectorRequestAuthenticator.Unauthorized error) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Connector authentication failed");
        } catch (ConnectorRequestAuthenticator.Forbidden error) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Connector scope denied");
        }
    }

    @ExceptionHandler(ConnectorInventoryCommandService.ConnectorRequestAuthenticatorScopeException.class)
    public ResponseEntity<Map<String, String>> forbidden() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("code", "forbidden"));
    }
}
