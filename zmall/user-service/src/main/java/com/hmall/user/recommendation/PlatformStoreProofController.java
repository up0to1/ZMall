package com.hmall.user.recommendation;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.user.authority.MallworkAuthService;
import com.hmall.user.authority.SourceAuthAuthenticator;
import com.hmall.user.authority.SourceAuthProperties;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import javax.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/users/internal/mallwork-auth")
public class PlatformStoreProofController {
    private final SourceAuthAuthenticator authenticator;
    private final MallworkAuthService sessions;
    private final SourceAuthProperties properties;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public PlatformStoreProofController(SourceAuthAuthenticator authenticator, MallworkAuthService sessions,
            SourceAuthProperties properties, JdbcTemplate jdbc, ObjectMapper json) {
        this.authenticator=authenticator; this.sessions=sessions; this.properties=properties; this.jdbc=jdbc; this.json=json;
    }

    @PostMapping(value="/store-proof", consumes="application/json", produces="application/json")
    public ResponseEntity<?> proof(@RequestBody byte[] body, HttpServletRequest request) {
        if(body.length>8192 || request.getQueryString()!=null) return fail(400);
        try {
            String client=authenticator.authenticate(request.getHeader("X-Source-Client-Id"),request.getHeader("X-Source-Timestamp"),
                    request.getHeader("X-Source-Nonce"),request.getHeader("X-Source-Signature"),request.getMethod(),request.getRequestURI(),body);
            if(!properties.getMallworkClientIds().contains(client)) return fail(403);
            JsonNode payload=json.reader().with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readTree(body);
            if(payload==null || !payload.isObject() || payload.size()!=3 || !payload.path("session_id").isTextual()
                    || !payload.path("access_token").isTextual()) return fail(400);
            JsonNode form=payload.path("form");
            if(!form.isObject() || form.size()!=1 || !form.path("store_id").isTextual()
                    || !form.path("store_id").textValue().matches("[1-9][0-9]{0,18}")) return fail(400);
            long store=Long.parseLong(form.get("store_id").textValue());
            var principal=sessions.verify(client,payload.get("session_id").textValue(),payload.get("access_token").textValue());
            if(!Integer.valueOf(3).equals(((Map<?,?>)principal.get("user")).get("role"))) return fail(403);
            var rows=jdbc.queryForList("SELECT s.user_id,u.authority_version FROM `hm-social`.shop s JOIN `user` u ON u.id=s.user_id WHERE s.id=? AND u.status=1",store);
            if(rows.size()!=1) return fail(404);
            long owner=((Number)rows.get(0).get("user_id")).longValue();
            long version=((Number)rows.get(0).get("authority_version")).longValue();
            if(owner<=0 || version<=0) return fail(403);
            sessions.verify(client,payload.get("session_id").textValue(),payload.get("access_token").textValue());
            long now=Instant.now().getEpochSecond();
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of(
                    "source_instance_id",properties.getInstanceId(),"store_id",Long.toString(store),
                    "owner_id",Long.toString(owner),"owner_version",version,"verified_at",now,"expires_at",now+300,
                    "proof_ref","source-store-"+UUID.randomUUID()));
        } catch(SourceAuthAuthenticator.SourceAuthException | MallworkAuthService.Denied denied) {
            return fail(401);
        } catch(java.io.IOException | IllegalArgumentException invalid) {
            return fail(400);
        }
    }

    private ResponseEntity<?> fail(int status) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("code","store_proof_denied"));
    }
}
