package com.hmall.trade.service;

import com.hmall.api.client.ItemClient;
import com.hmall.common.advice.CommonExceptionAdvice;
import com.hmall.common.utils.UserContext;
import com.hmall.trade.controller.InventoryReturnReceiptController;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class InventoryReturnReceiptHttpTest {
    private TradeInventoryFixture fixture;
    private MockMvc http;
    private static final String PATH="/orders/merchant/900/return-receipts";
    private static final String BODY="{\"lines\":[{\"orderDetailId\":11,\"quantity\":1}]}";
    @BeforeEach void setup() throws Exception {
        fixture=new TradeInventoryFixture(); fixture.migrate(); fixture.migrate("003_return_receipts.sql");
        fixture.jdbc.execute("CREATE TABLE `order` (id BIGINT PRIMARY KEY,status INT,order_type INT,consign_time DATETIME)");
        fixture.jdbc.execute("CREATE TABLE order_detail (id BIGINT PRIMARY KEY,order_id BIGINT,merchant_id BIGINT,item_id BIGINT,sku_id BIGINT,num INT)");
        fixture.jdbc.update("INSERT INTO `order` VALUES (900,5,1,NOW())");
        fixture.jdbc.update("INSERT INTO order_detail VALUES (11,900,7,1,101,3)");
        fixture.jdbc.update("INSERT INTO sku_order_inventory (order_id,deduct_payload) VALUES (900,?)",
                "{\"operationKey\":\"order:900\",\"operationType\":\"DEDUCT\",\"lines\":[{\"orderLineRef\":\"900:101\",\"itemId\":1,\"skuId\":101,\"num\":3}]}");
        var recovery=new InventoryRecoveryService(fixture.jdbc,fixture.manager,mock(ItemClient.class));
        var service=new InventoryReturnReceiptService(fixture.jdbc,fixture.manager,recovery);
        fixture.tx.executeWithoutResult(tx->service.authorize(900,7L));
        http=MockMvcBuilders.standaloneSetup(new InventoryReturnReceiptController(service))
                .setControllerAdvice(new CommonExceptionAdvice()).build();
    }
    @AfterEach void cleanup() throws Exception { UserContext.removeUser(); if(fixture!=null) fixture.close(); }
    @Test void sourceMerchantAuthenticationAndOwnershipAreRequired() throws Exception {
        http.perform(post(PATH).header("Idempotency-Key","box-1").contentType(MediaType.APPLICATION_JSON).content(BODY)).andExpect(status().isUnauthorized());
        UserContext.setUser(8L);
        http.perform(post(PATH).header("Idempotency-Key","box-1").contentType(MediaType.APPLICATION_JSON).content(BODY)).andExpect(status().isForbidden());
        assertEquals(0,fixture.count("SELECT COUNT(*) FROM inventory_return_receipt"));
    }
    @Test void quantitiesMustBePositiveJsonIntegersAndMerchantCannotBeSuppliedInBody() throws Exception {
        UserContext.setUser(7L);
        for(String quantity:new String[]{"1.5","\"1\"","true","0","-1"}) {
            http.perform(post(PATH).header("Idempotency-Key","box-1").contentType(MediaType.APPLICATION_JSON)
                    .content(BODY.replace("\"quantity\":1","\"quantity\":"+quantity))).andExpect(status().isBadRequest());
        }
        http.perform(post(PATH).header("Idempotency-Key","box-1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"merchantId\":8,\"lines\":[{\"orderDetailId\":11,\"quantity\":1}]}" )).andExpect(status().isBadRequest());
        assertEquals(0,fixture.count("SELECT COUNT(*) FROM inventory_return_receipt"));
    }
    @Test void postedReceiptIsDurableIdempotentAndChangedReplayIsConflict() throws Exception {
        UserContext.setUser(7L);
        for(int attempt=0;attempt<2;attempt++) {
            http.perform(post(PATH).header("Idempotency-Key","box-1").contentType(MediaType.APPLICATION_JSON).content(BODY))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PENDING"));
        }
        http.perform(post(PATH).header("Idempotency-Key","box-1").contentType(MediaType.APPLICATION_JSON)
                .content(BODY.replace("\"quantity\":1","\"quantity\":2"))).andExpect(status().isConflict());
        assertEquals(1,fixture.count("SELECT SUM(quantity) FROM inventory_return_receipt_line"));
        assertEquals(1,fixture.count("SELECT COUNT(*) FROM inventory_recovery_task"));
    }
}
