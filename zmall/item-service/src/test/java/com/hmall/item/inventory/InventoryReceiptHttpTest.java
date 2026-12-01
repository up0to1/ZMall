package com.hmall.item.inventory;

import com.hmall.common.utils.UserContext;
import com.hmall.item.controller.InventoryReceiptController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class InventoryReceiptHttpTest {
    private MysqlFixture fixture;
    private MockMvc http;

    @BeforeEach void setup() throws Exception {
        fixture = MysqlFixture.open(); fixture.seedLegacy(); fixture.migrate();
        fixture.prepareCacheBaseline();
        var source = new SingleConnectionDataSource(fixture.db, true);
        var jdbc = new JdbcTemplate(source);
        var commands = new InventoryCommandService(jdbc, new DataSourceTransactionManager(source));
        http = MockMvcBuilders.standaloneSetup(new InventoryReceiptController(new InventoryReceiptService(jdbc, commands)),
                new com.hmall.item.controller.InventorySkuStatusController(new InventorySkuStatusService(jdbc,commands))).build();
    }

    @AfterEach void cleanup() throws Exception {
        UserContext.removeUser();
        if (fixture != null) fixture.close();
    }

    @Test void receiptRequiresAuthenticatedMerchantAndOwnership() throws Exception {
        http.perform(post("/items/admin/inventory/receipts").header("Idempotency-Key", "box1")
                .contentType(MediaType.APPLICATION_JSON).content("{\"skuId\":101,\"quantity\":3}"))
                .andExpect(status().isUnauthorized());
        UserContext.setUser(8L);
        http.perform(post("/items/admin/inventory/receipts").header("Idempotency-Key", "box1")
                .contentType(MediaType.APPLICATION_JSON).content("{\"skuId\":101,\"quantity\":3}"))
                .andExpect(status().isForbidden());
        assertEquals(5, fixture.scalar("SELECT stock FROM sku WHERE id=101"));
    }

    @Test void postedReceiptIsIdempotentAndFractionalQuantityIsRejected() throws Exception {
        UserContext.setUser(7L);
        for (int retry = 0; retry < 2; retry++) {
            http.perform(post("/items/admin/inventory/receipts").header("Idempotency-Key", "box1")
                    .contentType(MediaType.APPLICATION_JSON).content("{\"skuId\":101,\"quantity\":3}"))
                    .andExpect(status().isOk());
        }
        http.perform(post("/items/admin/inventory/receipts").header("Idempotency-Key", "box2")
                .contentType(MediaType.APPLICATION_JSON).content("{\"skuId\":101,\"quantity\":1.5}"))
                .andExpect(status().isBadRequest());
        assertEquals(8, fixture.scalar("SELECT stock FROM sku WHERE id=101"));
    }

    @Test void skuStatusRouteAuthenticatesScopesAndReplaysOriginalRevision() throws Exception {
        fixture.applyMigration("006_catalog_revision.sql");
        String route="/items/admin/inventory/skus/101/status", body="{\"status\":0,\"expectedRevision\":0}";
        http.perform(put(route).header("Idempotency-Key","status1").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        UserContext.setUser(8L);
        http.perform(put(route).header("Idempotency-Key","status1").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        UserContext.setUser(7L);
        for(int attempt=0;attempt<2;attempt++) http.perform(put(route).header("Idempotency-Key","status1")
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk());
        assertEquals(0,fixture.scalar("SELECT status FROM sku WHERE id=101"));
        assertEquals(1,fixture.scalar("SELECT revision FROM sku WHERE id=101"));
        assertEquals(4,fixture.scalar("SELECT stock FROM item WHERE id=1"));
        http.perform(put(route).header("Idempotency-Key","status1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":1,\"expectedRevision\":1}")).andExpect(status().isConflict());
        http.perform(put(route).header("Idempotency-Key","status2").contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":1,\"expectedRevision\":0}")).andExpect(status().isConflict());
    }

    @Test void skuStatusRouteRejectsCoercionAndMissingRevisionOrKey() throws Exception {
        UserContext.setUser(7L); String route="/items/admin/inventory/skus/101/status";
        for(String body:new String[]{"{\"status\":0.5,\"expectedRevision\":0}","{\"status\":0,\"expectedRevision\":0.5}",
                "{\"status\":\"0\",\"expectedRevision\":0}","{\"status\":0}","null","{\"status\":2,\"expectedRevision\":0}"}) {
            http.perform(put(route).header("Idempotency-Key","invalid").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest());
        }
        http.perform(put(route).contentType(MediaType.APPLICATION_JSON).content("{\"status\":0,\"expectedRevision\":0}"))
                .andExpect(status().isBadRequest());
        assertEquals(0,fixture.scalar("SELECT COUNT(*) FROM inventory_operation"));
    }
}
