package com.hmall.user.controller;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.api.client.BuyerCartFactsClient;
import com.hmall.api.client.ItemClient;
import com.hmall.user.authority.MallworkAuthService;
import com.hmall.user.authority.SourceAuthAuthenticator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import javax.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.*;

@RestController
@RequestMapping("/users/internal/mallwork-auth")
public class MallworkCartFactsController {
    private final SourceAuthAuthenticator authenticator;
    private final MallworkAuthService sessions;
    private final BuyerCartFactsClient carts;
    private final ItemClient items;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final String permittedClient;

    public MallworkCartFactsController(SourceAuthAuthenticator authenticator, MallworkAuthService sessions,
            BuyerCartFactsClient carts, ItemClient items, JdbcTemplate jdbc, ObjectMapper json,
            @Value("${hm.source-authority.buyer-checkout-client:}") String permittedClient) {
        this.authenticator=authenticator; this.sessions=sessions; this.carts=carts; this.items=items;
        this.jdbc=jdbc; this.json=json; this.permittedClient=permittedClient;
    }

    @PostMapping(value="/cart-facts", consumes="application/json", produces="application/json")
    public ResponseEntity<?> read(@RequestBody byte[] body, HttpServletRequest request) {
        if(body.length>16384 || request.getQueryString()!=null) return fail(400,"INVALID_FACTS");
        try {
            String client=authenticator.authenticate(request.getHeader("X-Source-Client-Id"),request.getHeader("X-Source-Timestamp"),
                    request.getHeader("X-Source-Nonce"),request.getHeader("X-Source-Signature"),request.getMethod(),request.getRequestURI(),body);
            if(permittedClient.isBlank() || !permittedClient.equals(client)) return fail(403,"CLIENT_DENIED");
            JsonNode payload=json.reader().with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readTree(body);
            if(payload==null || !payload.isObject() || payload.size()!=3 || !payload.path("session_id").isTextual()
                    || !payload.path("access_token").isTextual()) return fail(400,"INVALID_FACTS");
            JsonNode form=payload.path("form");
            if(!form.isObject() || form.size()!=2 || !form.path("product_ids").isArray() || form.path("product_ids").size()>20
                    || !form.path("stores").isArray() || form.path("stores").size()>100) return fail(400,"INVALID_FACTS");
            Set<Long> stores=ids(form.get("stores"));
            Set<Long> products=ids(form.get("product_ids"));
            Map<String,Object> principal=sessions.verify(client,payload.get("session_id").textValue(),payload.get("access_token").textValue());
            String buyer=String.valueOf(((Map<?,?>)principal.get("user")).get("id"));
            List<Long> cart=carts.productIds(Long.valueOf(buyer));
            if(cart==null || cart.stream().anyMatch(id->id==null || id<=0)) return fail(503,"CART_UNAVAILABLE");
            List<Long> ordered=new ArrayList<>(new TreeSet<>(cart));
            boolean truncated=ordered.size()>100;
            List<Map<String,String>> current=cards(products,stores);
            List<Map<String,String>> currentCart=cards(ordered.subList(0,Math.min(100,ordered.size())),stores);
            sessions.verify(client,payload.get("session_id").textValue(),payload.get("access_token").textValue());
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("source_user_id",buyer,
                    "products",current,"cart",currentCart,"revision",UUID.randomUUID().toString(),
                    "observed_at",Instant.now().toString(),"truncated",truncated));
        } catch(SourceAuthAuthenticator.SourceAuthException | MallworkAuthService.Denied denied) {
            return fail(401,"DELEGATED_AUTH_DENIED");
        } catch(java.io.IOException | IllegalArgumentException invalid) {
            return fail(400,"INVALID_FACTS");
        } catch(feign.FeignException unavailable) {
            return fail(503,"CART_UNAVAILABLE");
        }
    }

    private Set<Long> ids(JsonNode values) {
        Set<Long> result=new LinkedHashSet<>();
        for(JsonNode value:values) {
            if(!value.isTextual() || !value.textValue().matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException();
            result.add(Long.valueOf(value.textValue()));
        }
        return result;
    }

    private List<Map<String,String>> cards(Collection<Long> products, Set<Long> stores) {
        List<Map<String,String>> result=new ArrayList<>();
        for(Long product:products) {
            var item=items.queryItemById(product);
            if(item==null || !product.equals(item.getId()) || item.getCreater()==null
                    || !Integer.valueOf(1).equals(item.getStatus()) || !Integer.valueOf(1).equals(item.getItemType())) continue;
            var owned=jdbc.queryForList("SELECT id FROM `hm-social`.shop WHERE user_id=? LIMIT 2",Long.class,item.getCreater());
            if(owned.size()==1 && stores.contains(owned.get(0))) result.add(Map.of("store_id",owned.get(0).toString(),"product_id",product.toString()));
        }
        return result;
    }

    private ResponseEntity<?> fail(int status,String code) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("reason_code",code));
    }
}
