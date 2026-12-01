package com.hmall.item.controller;

import com.fasterxml.jackson.databind.*;
import com.hmall.api.dto.InventoryCommandResultDTO;
import com.hmall.common.utils.UserContext;
import com.hmall.item.inventory.*;
import lombok.Data;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.io.IOException;
import java.util.Map;

@RestController
@RequestMapping("/items/admin/inventory/skus")
public class InventorySkuStatusController {
    private final InventorySkuStatusService service;
    private final ObjectMapper json=new ObjectMapper().disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    public InventorySkuStatusController(InventorySkuStatusService service) { this.service=service; }

    @Data public static class StatusRequest { private Integer status; private Long expectedRevision; }

    @PutMapping("/{skuId}/status")
    public InventoryCommandResultDTO change(@PathVariable Long skuId,@RequestHeader("Idempotency-Key") String key,
                                           @RequestBody byte[] body) {
        Long actor=UserContext.getUser();
        if(actor==null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED,"需要商家登录");
        try {
            var request=json.readValue(body,StatusRequest.class);
            if(request==null) throw new IllegalArgumentException("需要规格状态正文");
            return service.changeStatus(actor,key,skuId,request.getStatus(),request.getExpectedRevision());
        } catch(IOException error) { throw new IllegalArgumentException("无效规格状态正文",error); }
    }

    @ExceptionHandler(InventoryAuthorizationException.class)
    public ResponseEntity<Map<String,String>> forbidden(InventoryAuthorizationException error) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("code","forbidden","message",error.getMessage()));
    }
    @ExceptionHandler(InventoryConflictException.class)
    public ResponseEntity<Map<String,String>> conflict(InventoryConflictException error) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("code","conflict","message",error.getMessage()));
    }
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String,String>> invalid(IllegalArgumentException error) {
        return ResponseEntity.badRequest().body(Map.of("code","validation","message",error.getMessage()));
    }
}
