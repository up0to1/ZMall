package com.hmall.item.controller;

import com.hmall.common.connector.*;
import com.hmall.item.inventory.ConnectorReadService;
import com.hmall.item.inventory.ConnectorStatePendingException;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import javax.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;

/** Machine-to-machine, read-only source facts. This API independently verifies each signed request. */
@RestController
@RequestMapping("/connector/v1")
public class ConnectorCatalogController {
    private final ConnectorRequestAuthenticator authenticator;
    private final ConnectorReadService reads;

    public ConnectorCatalogController(ConnectorRequestAuthenticator authenticator, ConnectorReadService reads) {
        this.authenticator = authenticator;
        this.reads = reads;
    }

    @GetMapping("/catalog")
    public Map<String, Object> catalog(HttpServletRequest request,
            @RequestHeader(value = "X-Connector-Key-Id", required = false) String keyId,
            @RequestHeader(value = "X-Connector-Timestamp", required = false) String timestamp,
            @RequestHeader(value = "X-Connector-Nonce", required = false) String nonce,
            @RequestHeader(value = "X-Connector-Signature", required = false) String signature,
            @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "100") int limit) {
        return reads.catalog(auth(request, keyId, timestamp, nonce, signature, "catalog:read"), cursor, limit);
    }

    @GetMapping("/inventory")
    public Map<String, Object> inventory(HttpServletRequest request,
            @RequestHeader(value = "X-Connector-Key-Id", required = false) String keyId,
            @RequestHeader(value = "X-Connector-Timestamp", required = false) String timestamp,
            @RequestHeader(value = "X-Connector-Nonce", required = false) String nonce,
            @RequestHeader(value = "X-Connector-Signature", required = false) String signature,
            @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "100") int limit) {
        return reads.inventory(auth(request, keyId, timestamp, nonce, signature, "inventory:read"), cursor, limit);
    }

    @GetMapping("/inventory/{skuId}")
    public Map<String, Object> inventoryBySku(HttpServletRequest request, @PathVariable long skuId,
            @RequestHeader(value = "X-Connector-Key-Id", required = false) String keyId,
            @RequestHeader(value = "X-Connector-Timestamp", required = false) String timestamp,
            @RequestHeader(value = "X-Connector-Nonce", required = false) String nonce,
            @RequestHeader(value = "X-Connector-Signature", required = false) String signature) {
        return reads.inventoryBySku(auth(request, keyId, timestamp, nonce, signature, "inventory:read"), skuId);
    }

    @GetMapping("/receipts")
    public Map<String, Object> receipts(HttpServletRequest request,
            @RequestHeader(value = "X-Connector-Key-Id", required = false) String keyId,
            @RequestHeader(value = "X-Connector-Timestamp", required = false) String timestamp,
            @RequestHeader(value = "X-Connector-Nonce", required = false) String nonce,
            @RequestHeader(value = "X-Connector-Signature", required = false) String signature,
            @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "100") int limit) {
        return reads.receipts(auth(request, keyId, timestamp, nonce, signature, "receipts:read"), cursor, limit);
    }

    private ConnectorAccessContext auth(HttpServletRequest request, String keyId, String timestamp, String nonce,
                                        String signature, String scope) {
        String query = request.getQueryString();
        String target = request.getRequestURI() + (query == null ? "" : "?" + query);
        return ConnectorRequestSupport.authenticate(authenticator, keyId, request.getMethod(), target,
                timestamp, nonce, new byte[0], signature, scope);
    }

    @ExceptionHandler(ConnectorRequestAuthenticator.Unauthorized.class)
    public ResponseEntity<Map<String, String>> unauthorized() {
        return error(HttpStatus.UNAUTHORIZED, "unauthorized", "Connector authentication failed");
    }

    @ExceptionHandler(ConnectorRequestAuthenticator.Forbidden.class)
    public ResponseEntity<Map<String, String>> forbidden() {
        return error(HttpStatus.FORBIDDEN, "forbidden", "Connector scope denied");
    }

    @ExceptionHandler(ConnectorStatePendingException.class)
    public ResponseEntity<Map<String, String>> pending() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "1")
                .body(Map.of("code", "source_state_pending", "message", "状态待确认，请稍后重试"));
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Map<String, String>> notFound() {
        return error(HttpStatus.NOT_FOUND, "not_found", "Source resource not found");
    }

    @ExceptionHandler({IllegalArgumentException.class, SecurityException.class})
    public ResponseEntity<Map<String, String>> invalid(RuntimeException error) {
        return error(error instanceof SecurityException ? HttpStatus.FORBIDDEN : HttpStatus.BAD_REQUEST,
                "invalid_request", "Connector request is invalid");
    }

    private ResponseEntity<Map<String, String>> error(HttpStatus status, String code, String message) {
        Map<String, String> body = new LinkedHashMap<>(); body.put("code", code); body.put("message", message);
        return ResponseEntity.status(status).body(body);
    }
}
