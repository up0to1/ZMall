package com.hmall.user.controller;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hmall.api.client.BuyerCheckoutClient;
import com.hmall.api.dto.BuyerReturnCommand;
import com.hmall.common.utils.UserContext;
import com.hmall.user.authority.MallworkAuthService;
import com.hmall.user.authority.SourceAuthAuthenticator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import javax.servlet.http.HttpServletRequest;
import java.util.Map;

@RestController
@RequestMapping("/users/internal/mallwork-auth")
public class MallworkBuyerCheckoutController {
    private final SourceAuthAuthenticator authenticator;
    private final MallworkAuthService sessions;
    private final BuyerCheckoutClient trade;
    private final ObjectMapper json;
    private final String permittedClient;
    private final com.hmall.api.client.BuyerCatalogClient catalog;
    private final com.hmall.api.client.ItemClient items;
    private final com.hmall.api.client.SkuClient skus;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;

    public MallworkBuyerCheckoutController(SourceAuthAuthenticator authenticator, MallworkAuthService sessions,
            BuyerCheckoutClient trade,ObjectMapper json,@Value("${hm.source-authority.buyer-checkout-client:}") String permittedClient,
            com.hmall.api.client.ItemClient items, com.hmall.api.client.SkuClient skus, org.springframework.jdbc.core.JdbcTemplate jdbc,
            com.hmall.api.client.BuyerCatalogClient catalog) {
        this.catalog=catalog;
        this.items=items; this.skus=skus; this.jdbc=jdbc;
        this.authenticator=authenticator; this.sessions=sessions; this.trade=trade; this.json=json; this.permittedClient=permittedClient;
    }

    @PostMapping(value={"/checkout-preview","/checkout-confirm","/checkout-status","/checkout-options","/catalog-search","/checkout-orders","/checkout-aftersales","/checkout-returns"}, consumes="application/json", produces="application/json")
    public ResponseEntity<?> handle(@RequestBody byte[] body,HttpServletRequest request) {
        if (body.length>16384 || request.getQueryString()!=null) return fail(400,"INVALID_CHECKOUT");
        try {
            String client=authenticator.authenticate(request.getHeader("X-Source-Client-Id"),request.getHeader("X-Source-Timestamp"),
                    request.getHeader("X-Source-Nonce"),request.getHeader("X-Source-Signature"),request.getMethod(),request.getRequestURI(),body);
            if (permittedClient.isBlank() || !permittedClient.equals(client)) return fail(403,"CHECKOUT_NOT_ENABLED");
            JsonNode payload=json.reader().with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(body);
            if (payload==null || !payload.isObject() || payload.size()!=3 || !payload.path("session_id").isTextual()
                    || !payload.path("access_token").isTextual()) return fail(400,"INVALID_CHECKOUT");
            JsonNode input=payload.path("form");
            boolean confirm=request.getRequestURI().endsWith("/checkout-confirm");
            boolean status=request.getRequestURI().endsWith("/checkout-status");
            boolean options=request.getRequestURI().endsWith("/checkout-options");
            boolean search=request.getRequestURI().endsWith("/catalog-search");
            boolean orders=request.getRequestURI().endsWith("/checkout-orders");
            boolean aftersales=request.getRequestURI().endsWith("/checkout-aftersales");
            boolean returns=request.getRequestURI().endsWith("/checkout-returns");
            if(returns) {
                try { BuyerReturnCommand.parse(input); }
                catch(IllegalArgumentException invalid) { return fail(400,"RETURN_CASE_INVALID"); }
            } else if(aftersales) {
                if(!input.isObject() || input.size()!=4 || !validId(input.path("order_id")) || !validId(input.path("package_id"))
                        || !input.path("expected_status").isInt() || !input.path("action").isTextual()
                        || !java.util.Set.of("refund","cancel-return").contains(input.get("action").textValue()))
                    return fail(400,"INVALID_AFTERSALES");
            } else if(orders) {
                if(!input.isObject()) return fail(400,"INVALID_ORDER_QUERY");
            } else if(search) {
                if(!input.isObject() || input.size()!=1 || !input.path("keyword").isTextual() || input.get("keyword").textValue().length()>100)
                    return fail(400,"INVALID_SEARCH");
            } else if(options) {
                if(!input.isObject() || input.size()!=2 || !validId(input.path("storeId")) || !validId(input.path("itemId")))
                    return fail(400,"INVALID_CHECKOUT");
            } else if(status) {
                if(!input.isObject() || input.size()!=1 || !input.path("reference").asText("").matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
                    return fail(400,"INVALID_CHECKOUT");
            } else {
            if (!input.isObject() || input.size()!=(confirm?3:2) || !validId(input.path("addressId")) ||
                    !input.path("details").isArray() || input.path("details").isEmpty() || input.path("details").size()>50 ||
                    (confirm && (!input.path("buyerQuoteProof").isTextual() || input.path("buyerQuoteProof").asText().length()>150)))
                return fail(400,"INVALID_CHECKOUT");
            for(JsonNode line:input.path("details")) {
                if(!line.isObject() || line.size()!=3 || !validId(line.path("itemId")) || !validId(line.path("skuId"))
                        || !line.path("num").isInt() || line.path("num").intValue()<1 || line.path("num").intValue()>10000)
                    return fail(400,"INVALID_CHECKOUT");
            }
            }
            Map<String,Object> principal=sessions.verify(client,payload.get("session_id").textValue(),payload.get("access_token").textValue());
            String buyer=String.valueOf(((Map<?,?>)principal.get("user")).get("id"));
            ObjectNode form=input.deepCopy();
            form.put("paymentType",3);
            Long previous=UserContext.getUser();
            try {
                UserContext.setUser(Long.valueOf(buyer));
                if(returns) return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(trade.returns(buyer,input));
                if(aftersales) {
                    trade.aftersales(buyer, Long.valueOf(input.get("order_id").textValue()),
                            Long.valueOf(input.get("package_id").textValue()), input.get("action").textValue(),
                            input.get("expected_status").intValue());
                    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("updated",true));
                }
                if(orders) return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(trade.orders(buyer,input));
                if(search) {
                    var cards=new java.util.ArrayList<Map<String,Object>>();
                    for(var item:catalog.search(input.get("keyword").textValue().trim()).getList()) {
                        if(item==null || item.getId()==null || item.getCreater()==null || !Integer.valueOf(1).equals(item.getStatus()) ||
                                !Integer.valueOf(1).equals(item.getItemType()) || item.getName()==null) continue;
                        var stores=jdbc.queryForList("SELECT id FROM `hm-social`.shop WHERE user_id=? LIMIT 2",Long.class,item.getCreater());
                        if(stores.size()==1) {
                            var attributes=new java.util.LinkedHashMap<String,String>();
                            for(var entry:java.util.Map.of("category",java.util.Objects.toString(item.getCategory(),""),
                                    "brand",java.util.Objects.toString(item.getBrand(),"")).entrySet()) {
                                String value=entry.getValue().strip();
                                if(!value.isBlank() && value.length()<=64 && value.chars().noneMatch(character->character<32 || character==127))
                                    attributes.put(entry.getKey(),value);
                            }
                            cards.add(Map.of("product_id",item.getId().toString(),"store_id",stores.get(0).toString(),
                                    "title",item.getName(),"attributes",attributes));
                        }
                    }
                    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("products",cards));
                }
                if(options) {
                    Long itemId=Long.valueOf(input.get("itemId").textValue());
                    Long storeId=Long.valueOf(input.get("storeId").textValue());
                    var item=items.queryItemById(itemId);
                    if(item==null || !itemId.equals(item.getId()) || !Integer.valueOf(1).equals(item.getStatus()) ||
                            !Integer.valueOf(1).equals(item.getItemType()) || item.getCreater()==null ||
                            !Integer.valueOf(1).equals(jdbc.queryForObject("SELECT COUNT(*) FROM `hm-social`.shop WHERE id=? AND user_id=?",Integer.class,storeId,item.getCreater())))
                        return fail(403,"ITEM_NOT_IN_STORE");
                    var variants=new java.util.ArrayList<Map<String,Object>>();
                    for(var sku:skus.querySkusBySpuId(itemId)) {
                        if(sku!=null && itemId.equals(sku.getSpuId()) && sku.getId()!=null && sku.getId()>0 &&
                                Integer.valueOf(1).equals(sku.getStatus()) && sku.getStock()!=null && sku.getStock()>0 &&
                                sku.getPrice()!=null && sku.getPrice()>=0 && sku.getName()!=null && !sku.getName().isBlank())
                            variants.add(Map.of("sku_id",sku.getId().toString(),"spec",sku.getName(),"stock",sku.getStock(),"price_minor",sku.getPrice()));
                    }
                    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("store_id",storeId.toString(),
                            "product_id",itemId.toString(),"title",item.getName(),"skus",variants));
                }
                if(status) return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(trade.status(buyer,input.get("reference").textValue()));
                if(!confirm) return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(trade.preview(buyer,form));
                Long order=trade.confirm(buyer,form);
                if(order==null || order<=0) return fail(503,"CHECKOUT_UNCONFIRMED");
                return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("order_id",order.toString()));
            } finally {
                if(previous==null) UserContext.removeUser(); else UserContext.setUser(previous);
            }
        } catch(SourceAuthAuthenticator.SourceAuthException | MallworkAuthService.Denied denied) {
            return fail(401,"DELEGATED_AUTH_DENIED");
        } catch(java.io.IOException | NumberFormatException invalid) {
            return fail(400,"INVALID_CHECKOUT");
        } catch(feign.FeignException error) {
            if(request.getRequestURI().endsWith("/checkout-returns")) {
                if(java.util.Set.of(400,403,404,409).contains(error.status())) return fail(error.status(),"RETURN_CASE_REJECTED");
                return fail(503,"RETURN_CASE_UNCONFIRMED");
            }
            if(request.getRequestURI().endsWith("/checkout-aftersales") && java.util.Set.of(400,403,404,409).contains(error.status()))
                return fail(409,"AFTERSALES_STATE_UNCHANGED");
            return error.status()==409 ? fail(409,"CHECKOUT_CONFLICT") : fail(503,"CHECKOUT_UNCONFIRMED");
        }
    }
    private boolean validId(JsonNode id) {
        return id.isTextual() && id.textValue().matches("[1-9][0-9]{0,18}") && Long.parseLong(id.textValue())>0;
    }
    private ResponseEntity<?> fail(int status,String code) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("reason_code",code));
    }
}
