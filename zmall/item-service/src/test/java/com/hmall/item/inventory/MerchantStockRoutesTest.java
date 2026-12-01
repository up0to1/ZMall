package com.hmall.item.inventory;

import com.hmall.common.advice.CommonExceptionAdvice;
import com.hmall.item.controller.ItemController;
import com.hmall.item.controller.MerchantSkuStockController;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class MerchantStockRoutesTest {
    @Test void modeProbeIsGoneButSkuListingStillRequiresIdentity() throws Exception {
        var http = MockMvcBuilders.standaloneSetup(new ItemController(null, null, null),
                new MerchantSkuStockController(null, null)).setControllerAdvice(new CommonExceptionAdvice()).build();
        http.perform(get("/items/admin/stock/mode")).andExpect(status().isNotFound());
        String safeBody = "{\"code\":401,\"msg\":\"需要商家登录\",\"data\":null}";
        http.perform(get("/items/admin/stock/skus")).andExpect(status().isUnauthorized())
                .andExpect(content().json(safeBody, true));
        http.perform(put("/items/admin/stock/skus/101").header("Idempotency-Key", "probe")
                        .contentType("application/json").content("{}"))
                .andExpect(status().isUnauthorized()).andExpect(content().json(safeBody, true));
    }
}
