package com.hmall.user.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.user.authority.MallworkAuthService;
import com.hmall.user.authority.SourceAuthAuthenticator;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import javax.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/users/internal/mallwork-auth")
public class MallworkAuthController {
    private final SourceAuthAuthenticator authenticator;
    private final MallworkAuthService service;
    private final ObjectMapper mapper;
    public MallworkAuthController(SourceAuthAuthenticator authenticator, MallworkAuthService service, ObjectMapper mapper) {
        this.authenticator = authenticator; this.service = service; this.mapper = mapper;
    }

    @PostMapping(value={"/login","/refresh","/verify","/revoke","/checkout-addresses"}, consumes="application/json", produces="application/json")
    public ResponseEntity<?> handle(@RequestBody byte[] body, HttpServletRequest request) {
        if (request.getQueryString() != null || body.length > 8192) return error(400, "MALFORMED_REQUEST");
        try {
            String client = authenticator.authenticate(request.getHeader("X-Source-Client-Id"), request.getHeader("X-Source-Timestamp"),
                    request.getHeader("X-Source-Nonce"), request.getHeader("X-Source-Signature"), request.getMethod(), request.getRequestURI(), body);
            JsonNode json;
            try { json = mapper.reader().with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readTree(body); }
            catch (Exception malformed) { return error(400, "MALFORMED_REQUEST"); }
            String action = request.getRequestURI().substring(request.getRequestURI().lastIndexOf('/') + 1);
            Set<String> allowed = "login".equals(action) ? Set.of("username","password","remember_me","device_label")
                    : Set.of("session_id", "refresh".equals(action) ? "refresh_token" : "access_token");
            if (json == null || !json.isObject()) return error(400, "MALFORMED_REQUEST");
            java.util.Iterator<String> fields = json.fieldNames();
            while (fields.hasNext()) if (!allowed.contains(fields.next())) return error(400, "MALFORMED_REQUEST");
            if ("login".equals(action)) {
                if (!json.path("remember_me").isBoolean() || !json.path("device_label").isTextual()) return error(400,"MALFORMED_REQUEST");
                return ResponseEntity.ok(service.login(client, text(json,"username"), text(json,"password"), json.get("remember_me").booleanValue(), text(json,"device_label")));
            }
            String session = text(json, "session_id");
            if ("checkout-addresses".equals(action)) return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                    .body(service.checkoutAddresses(client, session, text(json,"access_token")));
            if ("refresh".equals(action)) return ResponseEntity.ok(service.refresh(client, session, text(json,"refresh_token")));
            if ("verify".equals(action)) return ResponseEntity.ok(service.verify(client, session, text(json,"access_token")));
            return ResponseEntity.ok(service.revoke(client, session, text(json,"access_token")));
        } catch (SourceAuthAuthenticator.SourceAuthException | MallworkAuthService.Denied denied) {
            return error(401, "DELEGATED_AUTH_DENIED");
        } catch (IllegalArgumentException invalid) { return error(400,"MALFORMED_REQUEST"); }
        catch (DataAccessException | IllegalStateException unavailable) { return error(503,"SOURCE_AUTH_UNAVAILABLE"); }
    }
    private String text(JsonNode json, String field) { if (!json.path(field).isTextual()) throw new IllegalArgumentException(); return json.get(field).textValue(); }
    private ResponseEntity<?> error(int status, String reason) { return ResponseEntity.status(status).body(Map.of("reason_code",reason)); }
}
