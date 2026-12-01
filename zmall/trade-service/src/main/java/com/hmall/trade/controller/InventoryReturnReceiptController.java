package com.hmall.trade.controller;

import com.hmall.trade.service.InventoryReturnReceiptService;
import com.hmall.trade.domain.dto.ReturnReceiptDTO;
import com.hmall.common.utils.UserContext;
import com.hmall.common.exception.CommonException;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.io.IOException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/orders/merchant")
public class InventoryReturnReceiptController {
    private final InventoryReturnReceiptService receipts;
    private final ObjectMapper json=JsonMapper.builder().disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    public InventoryReturnReceiptController(InventoryReturnReceiptService receipts) { this.receipts=receipts; }
    @PostMapping("/{orderId}/return-receipts")
    public ReturnReceiptDTO.Result receive(@PathVariable long orderId,@RequestHeader("Idempotency-Key") String key,@RequestBody byte[] body) {
        Long actor=UserContext.getUser();
        if(actor==null) throw new CommonException("需要商家登录", 401);
        if(body.length>65536) throw new CommonException("收货明细过大", 400);
        try { return receipts.receive(orderId,actor,key,json.readValue(body,ReturnReceiptDTO.class)); }
        catch(SecurityException error) { throw new CommonException(error.getMessage(), 403); }
        catch(IllegalStateException error) { throw new CommonException(error.getMessage(), 409); }
        catch(IOException | IllegalArgumentException error) { throw new CommonException("无效收货明细或缺少退货依据", 400); }
    }
}
