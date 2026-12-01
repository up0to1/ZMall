package com.hmall.item.inventory;

import com.hmall.common.utils.UserContext;
import com.hmall.item.controller.MerchantSkuStockController;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class MerchantSkuStockHttpTest {
    private MysqlFixture fixture;
    private MockMvc http;

    @BeforeEach void setup() throws Exception {
        fixture = MysqlFixture.open();
        fixture.seedLegacy();
        fixture.migrate();
        fixture.prepareCacheBaseline();
        fixture.execute("ALTER TABLE item ADD COLUMN name VARCHAR(120) NOT NULL DEFAULT ''");
        fixture.execute("ALTER TABLE sku ADD COLUMN sku_code VARCHAR(80) NOT NULL DEFAULT ''");
        fixture.execute("ALTER TABLE sku ADD COLUMN name VARCHAR(120) NOT NULL DEFAULT ''");
        fixture.execute("ALTER TABLE sku ADD COLUMN price INT NOT NULL DEFAULT 0");
        fixture.execute("ALTER TABLE sku ADD COLUMN spec_json JSON NULL");
        fixture.execute("ALTER TABLE sku ADD COLUMN sort INT NOT NULL DEFAULT 0");
        fixture.execute("UPDATE item SET name='商家甲衬衫',stock=9 WHERE id=1");
        fixture.execute("UPDATE sku SET sku_code=CONCAT('SKU-',id),name=CONCAT('规格-',id),price=12900,spec_json=JSON_OBJECT('size','M')");
        fixture.execute("INSERT INTO item(id,stock,status,item_type,creater,name) VALUES(2,1,1,1,8,'商家乙商品')");
        fixture.execute("INSERT INTO sku(id,spu_id,stock,status,is_default,revision,sku_code,name,price,spec_json,sort) "
                + "VALUES(201,2,1,1,1,0,'OTHER-1','他店规格',10000,JSON_OBJECT('size','S'),0)");

        var source = new SingleConnectionDataSource(fixture.db, true);
        var jdbc = new JdbcTemplate(source);
        var commands = new InventoryCommandService(jdbc, new DataSourceTransactionManager(source));
        http = MockMvcBuilders.standaloneSetup(new MerchantSkuStockController(jdbc, commands))
                .setControllerAdvice(new com.hmall.common.advice.CommonExceptionAdvice()).build();
    }

    @AfterEach void cleanup() throws Exception {
        UserContext.removeUser();
        if (fixture != null) fixture.close();
    }

    @Test void listingRequiresMerchantIdentityAndOnlyReturnsOwnedSkuRows() throws Exception {
        http.perform(get("/items/admin/stock/skus")).andExpect(status().isUnauthorized());
        UserContext.setUser(7L);
        http.perform(get("/items/admin/stock/skus").param("page", "1").param("size", "10"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.list[0].skuId").exists())
                .andExpect(jsonPath("$.list[0].productName").value("商家甲衬衫"));
        http.perform(get("/items/admin/stock/skus").param("lowStockThreshold", "4"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.list[0].skuId").value(102));
    }

    @Test void adjustmentIsOwnerScopedVersionedAndIdempotent() throws Exception {
        String body = "{\"targetStock\":8,\"expectedRevision\":0}";
        http.perform(put("/items/admin/stock/skus/101").header("Idempotency-Key", "stock-adjust-1")
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isUnauthorized());

        UserContext.setUser(7L);
        http.perform(put("/items/admin/stock/skus/201").header("Idempotency-Key", "stock-adjust-foreign")
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isNotFound());
        for (int attempt = 0; attempt < 2; attempt++) {
            http.perform(put("/items/admin/stock/skus/101").header("Idempotency-Key", "stock-adjust-1")
                    .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("SUCCEEDED"));
        }
        assertEquals(8, fixture.scalar("SELECT stock FROM sku WHERE id=101"));
        assertEquals(1, fixture.scalar("SELECT revision FROM sku WHERE id=101"));
        assertEquals(1, fixture.scalar("SELECT COUNT(*) FROM inventory_movement WHERE sku_id=101"));
        assertEquals(1, fixture.scalar("SELECT COUNT(*) FROM inventory_operation WHERE request_origin='ZMALL_UI' AND actor_user_id=7"));

        http.perform(put("/items/admin/stock/skus/101").header("Idempotency-Key", "stock-adjust-stale")
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isConflict());
        assertEquals(8, fixture.scalar("SELECT stock FROM sku WHERE id=101"));
    }

    @Test void fractionalOrMissingVersionsAreRejectedBeforeWriting() throws Exception {
        UserContext.setUser(7L);
        for (String body : new String[]{"{\"targetStock\":1.5,\"expectedRevision\":0}",
                "{\"targetStock\":1,\"expectedRevision\":0.5}", "{\"targetStock\":1}", "null"}) {
            http.perform(put("/items/admin/stock/skus/101").header("Idempotency-Key", "invalid-stock")
                    .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest());
        }
        assertEquals(0, fixture.scalar("SELECT COUNT(*) FROM inventory_operation"));
        assertEquals(5, fixture.scalar("SELECT stock FROM sku WHERE id=101"));
    }
}
