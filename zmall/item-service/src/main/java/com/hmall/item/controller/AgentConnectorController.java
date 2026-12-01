package com.hmall.item.controller;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.common.connector.ConnectorAccessContext;
import com.hmall.common.connector.ConnectorRequestAuthenticator;
import com.hmall.item.inventory.InventoryAuthorizationException;
import com.hmall.item.inventory.InventoryConflictException;
import com.hmall.item.inventory.SourceAuthorizationUnavailableException;
import com.hmall.item.replenishment.AgentConnectorService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import javax.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.Map;

@RestController
@RequestMapping("/connector/v1/agent")
public class AgentConnectorController {
    private final ConnectorRequestAuthenticator authenticator;
    private final AgentConnectorService service;
    private final ObjectMapper json;

    public AgentConnectorController(ConnectorRequestAuthenticator authenticator, AgentConnectorService service,
                                    ObjectMapper json) {
        this.authenticator = authenticator;
        this.service = service;
        this.json = json.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }

    @PostMapping("/query")
    public Map<String, Object> query(HttpServletRequest request, @RequestBody byte[] body) {
        ConnectorAccessContext access = authenticate(request, body);
        return service.query(access, parse(body));
    }

    @PostMapping("/commands")
    public Map<String, Object> execute(HttpServletRequest request, @RequestBody byte[] body) {
        ConnectorAccessContext access = authenticate(request, body);
        return service.execute(access, parse(body));
    }

    @PostMapping("/operations/status")
    public Map<String, Object> status(HttpServletRequest request, @RequestBody byte[] body) {
        ConnectorAccessContext access = authenticate(request, body);
        return service.status(access, parse(body));
    }

    private ConnectorAccessContext authenticate(HttpServletRequest request, byte[] body) {
        if (body.length > 16384 || request.getQueryString() != null) {
            throw new IllegalArgumentException("请求超限或包含不支持的查询参数");
        }
        for (String header : java.util.List.of("X-Connector-Key-Id", "X-Connector-Timestamp",
                "X-Connector-Nonce", "X-Connector-Signature")) {
            if (Collections.list(request.getHeaders(header)).size() != 1) {
                throw new ConnectorRequestAuthenticator.Unauthorized();
            }
        }
        return authenticator.authenticate(request.getHeader("X-Connector-Key-Id"), "POST", request.getRequestURI(),
                request.getHeader("X-Connector-Timestamp"), request.getHeader("X-Connector-Nonce"), body,
                request.getHeader("X-Connector-Signature"));
    }

    private JsonNode parse(byte[] body) {
        try { return json.readTree(body); }
        catch (Exception malformed) { throw new IllegalArgumentException("JSON 请求无效", malformed); }
    }

    @ExceptionHandler(ConnectorRequestAuthenticator.Unauthorized.class)
    public ResponseEntity<Map<String, String>> unauthorized() { return error(HttpStatus.UNAUTHORIZED, "unauthorized"); }

    @ExceptionHandler({SecurityException.class, InventoryAuthorizationException.class,
            ConnectorRequestAuthenticator.Forbidden.class})
    public ResponseEntity<Map<String, String>> forbidden() { return error(HttpStatus.FORBIDDEN, "forbidden"); }

    @ExceptionHandler(SourceAuthorizationUnavailableException.class)
    public ResponseEntity<Map<String, String>> unavailable() { return error(HttpStatus.SERVICE_UNAVAILABLE, "authorization_unavailable"); }

    @ExceptionHandler({IllegalStateException.class, InventoryConflictException.class})
    public ResponseEntity<Map<String, String>> conflict() { return error(HttpStatus.CONFLICT, "conflict"); }

    @ExceptionHandler({IllegalArgumentException.class, ArithmeticException.class})
    public ResponseEntity<Map<String, String>> invalid() { return error(HttpStatus.BAD_REQUEST, "invalid_request"); }

    private ResponseEntity<Map<String, String>> error(HttpStatus status, String code) {
        return ResponseEntity.status(status).body(Map.of("code", code));
    }
}
