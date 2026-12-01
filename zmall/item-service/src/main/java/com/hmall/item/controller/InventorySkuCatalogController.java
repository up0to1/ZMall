package com.hmall.item.controller;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.hmall.common.utils.UserContext;
import com.hmall.item.inventory.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.io.IOException;
import java.util.Map;

@RestController
@RequestMapping("/items/admin/inventory/skus")
public class InventorySkuCatalogController {
    private final InventorySkuCatalogService service;
    private final ObjectMapper json=new ObjectMapper().disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    public InventorySkuCatalogController(InventorySkuCatalogService service){this.service=service;}
    private Long actor(){Long actor=UserContext.getUser();if(actor==null||actor<=0)
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"需要商家登录");return actor;}
    @PostMapping
    public InventorySkuCatalogService.Result create(@RequestHeader("Idempotency-Key") String key,@RequestBody byte[] body) {
        Long actor=actor();return service.create(actor,key,decode(body,SkuCatalogRequest.Create.class));
    }
    @PutMapping("/{skuId}")
    public InventorySkuCatalogService.Result edit(@PathVariable Long skuId,@RequestHeader("Idempotency-Key") String key,@RequestBody byte[] body) {
        Long actor=actor();return service.edit(actor,key,skuId,decode(body,SkuCatalogRequest.Edit.class));
    }
    private <T>T decode(byte[] body,Class<T> type){try{return json.readValue(body,type);}
        catch(IOException error){throw new IllegalArgumentException("无效SKU正文",error);}}
    @ExceptionHandler(InventoryAuthorizationException.class)
    public ResponseEntity<Map<String,String>> forbidden(InventoryAuthorizationException error){return ResponseEntity.status(HttpStatus.FORBIDDEN)
            .body(Map.of("code","forbidden","message",error.getMessage()));}
    @ExceptionHandler(InventoryConflictException.class)
    public ResponseEntity<Map<String,String>> conflict(InventoryConflictException error){return ResponseEntity.status(HttpStatus.CONFLICT)
            .body(Map.of("code","conflict","message",error.getMessage()));}
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String,String>> invalid(IllegalArgumentException error){return ResponseEntity.badRequest()
            .body(Map.of("code","validation","message",error.getMessage()));}
}
