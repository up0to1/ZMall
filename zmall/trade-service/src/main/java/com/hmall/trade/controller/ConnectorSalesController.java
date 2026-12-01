package com.hmall.trade.controller;

import com.hmall.common.connector.*;
import com.hmall.trade.service.ConnectorSalesService;
import com.hmall.trade.service.ConnectorSalesPendingException;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import javax.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;

/** Signed, merchant-scoped SKU/day sales projection. */
@RestController
@RequestMapping("/connector/v1/sales")
public class ConnectorSalesController {
    private final ConnectorRequestAuthenticator authenticator;
    private final ConnectorSalesService sales;
    public ConnectorSalesController(ConnectorRequestAuthenticator authenticator, ConnectorSalesService sales) {
        this.authenticator = authenticator; this.sales = sales;
    }

    @GetMapping
    public Map<String, Object> read(HttpServletRequest request,
            @RequestHeader(value = "X-Connector-Key-Id", required = false) String keyId,
            @RequestHeader(value = "X-Connector-Timestamp", required = false) String timestamp,
            @RequestHeader(value = "X-Connector-Nonce", required = false) String nonce,
            @RequestHeader(value = "X-Connector-Signature", required = false) String signature,
            @RequestParam(required = false) String from, @RequestParam(required = false) String to,
            @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "100") int limit) {
        String query = request.getQueryString();
        String path = request.getRequestURI() + (query == null ? "" : "?" + query);
        ConnectorAccessContext context = ConnectorRequestSupport.authenticate(authenticator, keyId, request.getMethod(), path,
                timestamp, nonce, new byte[0], signature, "sales:read");
        try {
            return sales.sales(context, parse(from), parse(to), cursor, limit);
        } catch (DateTimeParseException invalid) {
            throw new IllegalArgumentException("Invalid sales date");
        }
    }

    @ExceptionHandler(ConnectorRequestAuthenticator.Unauthorized.class)
    public ResponseEntity<Map<String, String>> unauthorized() { return error(HttpStatus.UNAUTHORIZED, "unauthorized"); }
    @ExceptionHandler(ConnectorRequestAuthenticator.Forbidden.class)
    public ResponseEntity<Map<String, String>> forbidden() { return error(HttpStatus.FORBIDDEN, "forbidden"); }
    @ExceptionHandler(ConnectorSalesPendingException.class)
    public ResponseEntity<Map<String, String>> pending() {
        Map<String, String> body = new LinkedHashMap<>(); body.put("code", "source_state_pending");
        body.put("message", "状态待确认，请稍后重试");
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "1").body(body);
    }
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalid() { return error(HttpStatus.BAD_REQUEST, "invalid_request"); }
    private ResponseEntity<Map<String, String>> error(HttpStatus status, String code) {
        Map<String, String> body = new LinkedHashMap<>(); body.put("code", code); body.put("message", "Connector request is invalid");
        return ResponseEntity.status(status).body(body);
    }
    private static LocalDate parse(String value) { return value == null || value.isBlank() ? null : LocalDate.parse(value); }
}
