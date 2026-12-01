package com.hmall.user.recommendation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.user.authority.MallworkAuthService;
import com.hmall.user.authority.SourceAuthAuthenticator;
import com.hmall.user.authority.SourceAuthProperties;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import javax.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.Set;
import java.util.ArrayList;
import java.util.List;

@RestController
public class RecommendationSyncController {
    private final SourceAuthAuthenticator authenticator;
    private final MallworkAuthService sessions;
    private final RecommendationEventProducer producer;
    private final SourceAuthProperties properties;
    private final ObjectMapper mapper;

    public RecommendationSyncController(SourceAuthAuthenticator authenticator, MallworkAuthService sessions,
                                        RecommendationEventProducer producer, SourceAuthProperties properties, ObjectMapper mapper) {
        this.authenticator = authenticator;
        this.sessions = sessions;
        this.producer = producer;
        this.properties = properties;
        this.mapper = mapper;
    }

    @PostMapping(value="/users/internal/mallwork-auth/recommendation-consent", consumes="application/json", produces="application/json")
    public ResponseEntity<?> sync(@RequestBody byte[] body, HttpServletRequest request) {
        if (body.length > 8192 || request.getQueryString() != null) return ResponseEntity.badRequest().build();
        try {
            String client = authenticator.authenticate(request.getHeader("X-Source-Client-Id"), request.getHeader("X-Source-Timestamp"),
                    request.getHeader("X-Source-Nonce"), request.getHeader("X-Source-Signature"), request.getMethod(), request.getRequestURI(), body);
            if (!properties.getMallworkClientIds().contains(client)) return ResponseEntity.status(403).build();
            JsonNode json = mapper.reader().with(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readTree(body);
            fields(json, Set.of("session_id", "access_token", "form"));
            Map<String,Object> identity = sessions.verify(client, text(json, "session_id"), text(json, "access_token"));
            Map<?,?> user = (Map<?,?>) identity.get("user");
            int role = ((Number) user.get("role")).intValue();
            if (role < 1 || role > 3) return ResponseEntity.status(403).build();
            long userId = Long.parseLong(user.get("id").toString());
            JsonNode form = json.get("form");
            fields(form, Set.of("operation", "revision", "buyer_id", "stores", "policyVersion"));
            if (!RecommendationEventProducer.POLICY.equals(text(form, "policyVersion"))
                    || !form.path("revision").isIntegralNumber() || !form.path("revision").canConvertToLong()
                    || !form.path("stores").isArray() || form.path("stores").size() > 64) throw new IllegalArgumentException();
            List<Long> stores = new ArrayList<>();
            for (JsonNode store : form.get("stores")) {
                if (!store.isTextual() || !store.textValue().matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException();
                long storeId = Long.parseLong(store.textValue());
                if (storeId <= 0 || stores.contains(storeId)) throw new IllegalArgumentException();
                stores.add(storeId);
            }
            return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore()).body(
                    producer.synchronize(userId, client, text(form, "buyer_id"), text(form, "operation"), form.get("revision").longValue(), stores));
        } catch (RecommendationEventProducer.SourceAccountDenied denied) {
            return ResponseEntity.status(403).body(Map.of("reason_code", "SOURCE_ACCOUNT_DENIED"));
        } catch (SourceAuthAuthenticator.SourceAuthException | MallworkAuthService.Denied denied) {
            return ResponseEntity.status(401).body(Map.of("reason_code", "DELEGATED_AUTH_DENIED"));
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().build();
        } catch (RecommendationEventProducer.SyncConflict conflict) {
            return ResponseEntity.status(409).build();
        } catch (Exception unavailable) {
            return ResponseEntity.status(503).body(Map.of("reason_code", "CONSENT_SYNC_UNAVAILABLE"));
        }
    }

    private void fields(JsonNode json, Set<String> expected) {
        if (json == null || !json.isObject() || json.size() != expected.size()) throw new IllegalArgumentException();
        json.fieldNames().forEachRemaining(field -> { if (!expected.contains(field)) throw new IllegalArgumentException(); });
    }
    private String text(JsonNode json, String field) {
        if (!json.path(field).isTextual() || json.path(field).textValue().isEmpty()) throw new IllegalArgumentException();
        return json.get(field).textValue();
    }
}
