package com.hmall.item.inventory;

import com.fasterxml.jackson.databind.*;
import com.hmall.common.utils.UserContext;
import com.hmall.item.controller.InventorySkuStatusController;
import org.junit.jupiter.api.*;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.junit.jupiter.api.Assertions.*;
import java.util.concurrent.*;
import java.util.Collections;
import com.hmall.api.dto.*;

class SkuCatalogHttpTest {
    private MysqlFixture fixture;
    private MockMvc http;
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager manager;
    private final ObjectMapper json=new ObjectMapper();
    private final String create="{\"itemId\":1,\"skuCode\":\"WHITE-S\",\"name\":\"White S\",\"price\":1000,"
            + "\"specification\":{\"color\":\"white\",\"size\":\"S\"}}";

    @BeforeEach void setup() throws Exception {
        fixture=MysqlFixture.open();fixture.seedLegacy();fixture.migrate();
        fixture.prepareCacheBaseline();
        fixture.applyMigration("006_catalog_revision.sql");
        fixture.execute("ALTER TABLE item ADD price INT DEFAULT 1000;UPDATE item SET stock=9");
        fixture.execute("ALTER TABLE sku MODIFY id BIGINT NOT NULL AUTO_INCREMENT,MODIFY status TINYINT(1) NOT NULL DEFAULT 1,"
                + "MODIFY is_default TINYINT(1) NOT NULL DEFAULT 0,ADD sku_code VARCHAR(64),ADD name VARCHAR(200),"
                + "ADD price INT NOT NULL DEFAULT 1000,ADD image VARCHAR(512),ADD spec_json JSON,ADD bar_code VARCHAR(64),"
                + "ADD sort INT NOT NULL DEFAULT 0,ADD create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,"
                + "ADD update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,"
                + "ADD UNIQUE KEY uk_spu_code(spu_id,sku_code)");
        var source=fixture.newDataSource();jdbc=new JdbcTemplate(source);manager=new DataSourceTransactionManager(source);
        http=MockMvcBuilders.standaloneSetup(new InventorySkuStatusController(
                new InventorySkuStatusService(jdbc,new InventoryCommandService(jdbc,manager))),
                new com.hmall.item.controller.InventorySkuCatalogController(new InventorySkuCatalogService(jdbc,manager))).build();
        UserContext.setUser(7L);
    }
    @AfterEach void cleanup() throws Exception {UserContext.removeUser();if(fixture!=null)fixture.close();}

    private JsonNode createSku(String key,String body) throws Exception {
        var reply=http.perform(post("/items/admin/inventory/skus").header("Idempotency-Key",key)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk()).andReturn();
        return json.readTree(reply.getResponse().getContentAsByteArray());
    }

    @Test void creationIsIdempotentDisabledAndZeroStockWithVersionedFacts() throws Exception {
        var first=createSku("create1",create);var again=createSku("create1",create);
        assertEquals(first,again);long id=first.get("skuId").asLong();
        assertEquals(0,fixture.scalar("SELECT stock FROM sku WHERE id="+id));
        assertEquals(0,fixture.scalar("SELECT status FROM sku WHERE id="+id));
        assertEquals(1,fixture.scalar("SELECT revision FROM sku WHERE id="+id));
        assertEquals(9,fixture.scalar("SELECT stock FROM item WHERE id=1"));
        assertEquals(3,fixture.scalar("SELECT COUNT(*) FROM sku"));
        assertEquals(2,fixture.scalar("SELECT COUNT(*) FROM connector_outbox"));
        assertEquals(0,fixture.scalar("SELECT SUM(ABS(delta)) FROM inventory_movement"));
    }

    @Test void metadataEditPreservesSpecificationAndRejectsOldRevision() throws Exception {
        long id=createSku("create1",create).get("skuId").asLong();String route="/items/admin/inventory/skus/"+id;
        String edit="{\"name\":\"New display name\",\"price\":1200,\"expectedRevision\":1}";
        for(int retry=0;retry<2;retry++) http.perform(put(route).header("Idempotency-Key","edit1")
                .contentType(MediaType.APPLICATION_JSON).content(edit)).andExpect(status().isOk());
        assertEquals(1200,fixture.scalar("SELECT price FROM sku WHERE id="+id));
        assertEquals(2,fixture.scalar("SELECT revision FROM sku WHERE id="+id));
        assertEquals("WHITE-S",jdbc.queryForObject("SELECT sku_code FROM sku WHERE id=?",String.class,id));
        assertEquals("white",jdbc.queryForObject("SELECT JSON_UNQUOTE(JSON_EXTRACT(spec_json,'$.color')) FROM sku WHERE id=?",String.class,id));
        http.perform(put(route).header("Idempotency-Key","edit2").contentType(MediaType.APPLICATION_JSON).content(edit))
                .andExpect(status().isConflict());
        http.perform(put(route).header("Idempotency-Key","edit1").contentType(MediaType.APPLICATION_JSON)
                .content(edit.replace("1200","1300"))).andExpect(status().isConflict());
    }

    @Test void creationAndEditingRequireMerchantOwnership() throws Exception {
        UserContext.removeUser();http.perform(post("/items/admin/inventory/skus").header("Idempotency-Key","one")
                .contentType(MediaType.APPLICATION_JSON).content(create)).andExpect(status().isUnauthorized());
        UserContext.setUser(8L);http.perform(post("/items/admin/inventory/skus").header("Idempotency-Key","one")
                .contentType(MediaType.APPLICATION_JSON).content(create)).andExpect(status().isForbidden());
        assertEquals(2,fixture.scalar("SELECT COUNT(*) FROM sku"));
        UserContext.setUser(7L);long id=createSku("owner",create).get("skuId").asLong();UserContext.setUser(8L);
        http.perform(put("/items/admin/inventory/skus/"+id).header("Idempotency-Key","edit-other")
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Other\",\"price\":1200,\"expectedRevision\":1}"))
                .andExpect(status().isForbidden());
        assertEquals(1000,fixture.scalar("SELECT price FROM sku WHERE id="+id));
        assertEquals(1,fixture.scalar("SELECT revision FROM sku WHERE id="+id));
    }

    @Test void forbiddenFieldsAndMalformedDataCannotMutateSku() throws Exception {
        long id=createSku("create1",create).get("skuId").asLong();String route="/items/admin/inventory/skus/"+id;
        for(String field:new String[]{"skuCode","specification","spuId","stock","status","isDefault","revision"}) {
            http.perform(put(route).header("Idempotency-Key","bad").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"name\":\"bad\",\"price\":1200,\"expectedRevision\":1,\""+field+"\":0}"))
                    .andExpect(status().isBadRequest());
        }
        for(String body:new String[]{create.replace("1000","1.5"),create.replace("1000","-1"),
                create.replace("\"white\"","42"),create.replace("\"WHITE-S\"","\"\""),"null"}) {
            http.perform(post("/items/admin/inventory/skus").header("Idempotency-Key","bad")
                    .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest());
        }
        assertEquals(1,fixture.scalar("SELECT revision FROM sku WHERE id="+id));
        assertEquals(3,fixture.scalar("SELECT COUNT(*) FROM sku"));
    }

    @Test void duplicateCodesAndSpecificationAndChangedPayloadCannotCreateAgain() throws Exception {
        createSku("create1",create);
        for(String body:new String[]{create.replace("WHITE-S","white-s").replace("\"S\"","\"M\""),
                create.replace("WHITE-S","OTHER")}) {
            http.perform(post("/items/admin/inventory/skus").header("Idempotency-Key","create2")
                    .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isConflict());
        }
        http.perform(post("/items/admin/inventory/skus").header("Idempotency-Key","create1")
                .contentType(MediaType.APPLICATION_JSON).content(create.replace("1000","1200"))).andExpect(status().isConflict());
        assertEquals(3,fixture.scalar("SELECT COUNT(*) FROM sku"));
    }

    @Test void firstSkuBecomesDefaultAndItsPriceMirrorUpdatesButOldQuoteCannotDeduct() throws Exception {
        fixture.execute("DELETE FROM sku;UPDATE item SET stock=0");
        long id=createSku("first",create).get("skuId").asLong();
        assertEquals(1,fixture.scalar("SELECT is_default FROM sku WHERE id="+id));
        var commands=new InventoryCommandService(jdbc,manager);
        var receive=new InventoryCommandDTO();receive.setOperationKey("receive:one");receive.setOperationType("RECEIVE");receive.setMerchantId(7L);
        var line=new InventoryCommandLineDTO();line.setSkuId(id);line.setItemId(1L);line.setNum(5);line.setOrderLineRef("line1");
        receive.setLines(Collections.singletonList(line));commands.execute(receive);
        new InventorySkuStatusService(jdbc,commands).changeStatus(7L,"enable",id,1,2L);
        var stale=new InventoryCommandDTO();stale.setOperationKey("order:stale");stale.setOperationType("DEDUCT");
        stale.setExpectedRevisions(Collections.singletonMap(Long.toString(id),3L));stale.setLines(Collections.singletonList(line));
        http.perform(put("/items/admin/inventory/skus/"+id).header("Idempotency-Key","price1")
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"New name\",\"price\":1200,\"expectedRevision\":3}"))
                .andExpect(status().isOk());
        assertEquals(1200,fixture.scalar("SELECT price FROM item WHERE id=1"));
        assertThrows(InventoryConflictException.class,()->commands.execute(stale));
        assertEquals(5,fixture.scalar("SELECT stock FROM sku WHERE id="+id));
    }

    @Test void creationRollsBackIdentityAndFactsWhenCatalogEventFails() throws Exception {
        fixture.execute("ALTER TABLE connector_outbox ADD CONSTRAINT ck_fail_catalog CHECK(event_type <> 'catalog.product.changed')");
        Exception failure=assertThrows(Exception.class,()->createSku("create1",create));
        assertTrue(org.springframework.core.NestedExceptionUtils.getMostSpecificCause(failure) instanceof java.sql.SQLException);
        assertEquals(2,fixture.scalar("SELECT COUNT(*) FROM sku"));
        assertEquals(0,fixture.scalar("SELECT COUNT(*) FROM inventory_operation"));
        assertEquals(0,fixture.scalar("SELECT COUNT(*) FROM inventory_movement"));
        assertEquals(0,fixture.scalar("SELECT COUNT(*) FROM connector_outbox"));
        assertEquals(0,fixture.scalar("SELECT catalog_revision FROM item WHERE id=1"));
    }

    @Test void concurrentCreationWithSameKeyReturnsOneStableIdentity() throws Exception {
        var pool=Executors.newFixedThreadPool(2);var start=new CountDownLatch(1);
        Callable<JsonNode> submit=()->{start.await();UserContext.setUser(7L);try{return createSku("same",create);}finally{UserContext.removeUser();}};
        try {
            var first=pool.submit(submit);var second=pool.submit(submit);start.countDown();
            assertEquals(first.get(30,TimeUnit.SECONDS),second.get(30,TimeUnit.SECONDS));
            assertEquals(3,fixture.scalar("SELECT COUNT(*) FROM sku"));
            assertEquals(1,fixture.scalar("SELECT COUNT(*) FROM inventory_operation"));
        }finally{pool.shutdownNow();assertTrue(pool.awaitTermination(30,TimeUnit.SECONDS));}
    }

    @Test void editRollsBackPriceMirrorRevisionAndFactsWhenCatalogEventFails() throws Exception {
        fixture.execute("DELETE FROM sku;UPDATE item SET stock=0");
        long id=createSku("first",create).get("skuId").asLong();
        fixture.execute("ALTER TABLE connector_outbox ADD CONSTRAINT ck_fail_catalog CHECK(event_type <> 'catalog.product.changed' OR resource_revision=1)");
        Exception failure=assertThrows(Exception.class,()->http.perform(put("/items/admin/inventory/skus/"+id)
                .header("Idempotency-Key","edit1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"New\",\"price\":1200,\"expectedRevision\":1}")));
        assertTrue(org.springframework.core.NestedExceptionUtils.getMostSpecificCause(failure) instanceof java.sql.SQLException);
        assertEquals(1000,fixture.scalar("SELECT price FROM sku WHERE id="+id));
        assertEquals(1000,fixture.scalar("SELECT price FROM item WHERE id=1"));
        assertEquals(1,fixture.scalar("SELECT revision FROM sku WHERE id="+id));
        assertEquals(1,fixture.scalar("SELECT catalog_revision FROM item WHERE id=1"));
        assertEquals(1,fixture.scalar("SELECT COUNT(*) FROM inventory_operation"));
        assertEquals(1,fixture.scalar("SELECT COUNT(*) FROM inventory_movement"));
        assertEquals(2,fixture.scalar("SELECT COUNT(*) FROM connector_outbox"));
    }

    @Test void unknownOrDeletedParentAndUnreconciledStockCannotCreateSku() throws Exception {
        fixture.execute("UPDATE item SET stock=99");
        http.perform(post("/items/admin/inventory/skus").header("Idempotency-Key","one")
                .contentType(MediaType.APPLICATION_JSON).content(create)).andExpect(status().isConflict());
        for(String sql:new String[]{"UPDATE item SET stock=9,status=3","UPDATE item SET status=1,item_type=2",
                "UPDATE item SET item_type=NULL"}) {
            fixture.execute(sql);http.perform(post("/items/admin/inventory/skus").header("Idempotency-Key","one")
                    .contentType(MediaType.APPLICATION_JSON).content(create)).andExpect(status().isBadRequest());
        }
        assertEquals(2,fixture.scalar("SELECT COUNT(*) FROM sku"));
    }
}
