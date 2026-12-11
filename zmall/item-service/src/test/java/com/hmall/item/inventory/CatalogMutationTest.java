package com.hmall.item.inventory;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.hmall.api.client.TradeClient;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.utils.RabbitMqHelper;
import com.hmall.item.domain.po.Item;
import com.hmall.item.mapper.*;
import com.hmall.item.service.IItemService;
import com.hmall.item.service.impl.ItemServiceImpl;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import com.hmall.api.dto.InventoryCommandDTO;
import com.hmall.api.dto.InventoryCommandLineDTO;
import io.seata.core.context.RootContext;
import java.util.Collections;
import com.hmall.item.controller.ItemController;
import com.hmall.common.config.CacheClient;
import com.hmall.common.domain.PageQuery;
import com.hmall.common.service.FileStorageStrategy;
import com.hmall.api.dto.ItemDTO;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.hmall.common.utils.UserContext;

/** Real MySQL/MyBatis/transaction proxy; only unrelated MQ, Redis and trade transport are doubles. */
class CatalogMutationTest {
    private MysqlFixture fixture;
    private IItemService items;
    private ItemServiceImpl target;
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager manager;

    @BeforeEach void setup() throws Exception {
        fixture = MysqlFixture.open(); fixture.seedLegacy(); fixture.migrate();
        fixture.prepareCacheBaseline();
        fixture.applyMigration("006_catalog_revision.sql");
        fixture.execute("ALTER TABLE item MODIFY id BIGINT NOT NULL AUTO_INCREMENT");
        fixture.execute("ALTER TABLE item ADD name VARCHAR(200), ADD price INT, ADD cost_price INT, ADD image TEXT, "
                + "ADD category VARCHAR(100), ADD brand VARCHAR(100), ADD sold INT, ADD comment_count INT, ADD isAD BOOLEAN, "
                + "ADD description TEXT, ADD main_images TEXT, ADD detail_images TEXT, "
                + "ADD target_gender VARCHAR(20), ADD care_instructions TEXT, ADD origin VARCHAR(100), ADD weight INT, "
                + "ADD spu_code VARCHAR(100), ADD category_id BIGINT, ADD create_time DATETIME, ADD update_time DATETIME, "
                + "ADD updater BIGINT, ADD size_chart_id BIGINT");
        fixture.execute("UPDATE item SET stock=9, name='original', category='非穿搭测试'");
        fixture.execute("CREATE TABLE spu_attr_value (id BIGINT AUTO_INCREMENT PRIMARY KEY,spu_id BIGINT,attribute_id BIGINT,"
                + "value VARCHAR(100),create_time DATETIME)");
        fixture.execute("INSERT INTO spu_attr_value (spu_id,attribute_id,value) VALUES (1,3,'cotton')");
        var source = fixture.newDataSource(); jdbc = new JdbcTemplate(source);
        manager = new DataSourceTransactionManager(source);
        var configuration = new MybatisConfiguration(); configuration.addMapper(ItemMapper.class);
        configuration.addMapper(SpuAttrValueMapper.class);
        var factory = new MybatisSqlSessionFactoryBean(); factory.setConfiguration(configuration); factory.setDataSource(source);
        var session = new SqlSessionTemplate(factory.getObject());
        target = new ItemServiceImpl(session.getMapper(SpuAttrValueMapper.class),
                mock(AttributeValueMapper.class), mock(TradeClient.class), mock(StringRedisTemplate.class));
        ReflectionTestUtils.setField(target, "baseMapper", session.getMapper(ItemMapper.class));
        ReflectionTestUtils.setField(target, "entityClass", Item.class);
        ReflectionTestUtils.setField(target, "catalogRevisions", new CatalogRevisionWriter(jdbc));
        var proxy = new ProxyFactory(target);
        proxy.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        items = (IItemService) proxy.getProxy();
    }

    @AfterEach void cleanup() throws Exception { UserContext.removeUser(); if (fixture != null) fixture.close(); }

    @Test void categoryExitFreezeRelistAndDeletionEachRecordAnInvalidation() throws Exception {
        fixture.execute("UPDATE item SET category='上衣' WHERE id=1");
        assertTrue(items.updateById(new Item().setId(1L).setCategory("非穿搭测试")));
        assertTrue(items.updateById(new Item().setId(1L).setCategory("上衣")));
        new TransactionTemplate(manager).execute(s -> {
            new com.hmall.item.controller.MerchantReferenceController(jdbc, items).unlist(7L);
            return null;
        });
        assertEquals(2, fixture.scalar("SELECT status FROM item WHERE id=1"));
        assertTrue(items.updateById(new Item().setId(1L).setStatus(1)));
        assertTrue(items.removeById(1L));
        assertEquals(5, fixture.scalar("SELECT COUNT(*) FROM item_sync_event WHERE item_id=1"));
        assertEquals(5, fixture.scalar("SELECT COUNT(DISTINCT event_seq) FROM item_sync_event"));
    }

    @Test void normalProductDeletionKeepsOriginalSkuAndProductIdentity() throws Exception {
        assertTrue(items.removeById(1L));
        assertEquals(1, fixture.scalar("SELECT COUNT(*) FROM item WHERE id=1"));
        assertEquals(3, fixture.scalar("SELECT status FROM item WHERE id=1"));
        assertEquals(2, fixture.scalar("SELECT COUNT(*) FROM sku WHERE spu_id=1"));
        assertEquals(1, fixture.scalar("SELECT COUNT(*) FROM spu_attr_value WHERE spu_id=1"));
    }

    @Test void productAndEavChangeRekeysDetailAndRollbackRestoresItsToken() {
        String before=jdbc.queryForObject("SELECT version_token FROM item_detail_cache_state WHERE item_id=1",String.class);
        var dto=new ItemDTO();dto.setMaterial("linen");
        items.updateItemWithEav(new Item().setId(1L).setName("renamed"),dto);
        String after=jdbc.queryForObject("SELECT version_token FROM item_detail_cache_state WHERE item_id=1",String.class);
        assertNotEquals(before,after);
        assertEquals("linen",jdbc.queryForObject("SELECT value FROM spu_attr_value WHERE spu_id=1 AND attribute_id=3",String.class));
        assertThrows(IllegalStateException.class,()->new TransactionTemplate(manager).execute(s->{
            items.updateById(new Item().setId(1L).setStatus(2));throw new IllegalStateException("rollback");
        }));
        assertEquals(after,jdbc.queryForObject("SELECT version_token FROM item_detail_cache_state WHERE item_id=1",String.class));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM item_detail_cache_event",Integer.class));
    }

    @Test void metadataCannotSwitchInventoryModelToBypassSkuLedger() throws Exception {
        assertThrows(BadRequestException.class, () -> items.updateById(new Item().setId(1L).setItemType(2)));
        assertEquals(1, fixture.scalar("SELECT item_type FROM item WHERE id=1"));
    }

    @Test void metadataCannotReassignMerchantOwnership() throws Exception {
        assertThrows(BadRequestException.class, () -> items.updateById(new Item().setId(1L).setCreater(8L)));
        assertEquals(7, fixture.scalar("SELECT creater FROM item WHERE id=1"));
    }

    @Test void metadataAndStatusEachAdvanceCatalogRevisionWithDurableEvents() throws Exception {
        assertTrue(items.updateById(new Item().setId(1L).setName("renamed").setStock(9)));
        assertTrue(items.updateById(new Item().setId(1L).setStatus(2)));
        assertEquals("renamed", jdbc.queryForObject("SELECT name FROM item WHERE id=1", String.class));
        assertEquals(9, fixture.scalar("SELECT stock FROM item WHERE id=1"));
        assertEquals(2, fixture.scalar("SELECT catalog_revision FROM item WHERE id=1"));
        assertEquals(2, fixture.scalar("SELECT COUNT(*) FROM connector_outbox WHERE event_type='catalog.product.changed' "
                + "AND merchant_id=7 AND resource_id='1' AND status='PENDING'"));
        assertEquals(2, fixture.scalar("SELECT MAX(resource_revision) FROM connector_outbox"));
        assertEquals(0, fixture.scalar("SELECT COUNT(*) FROM inventory_movement"));
    }

    @Test void rollbackErasesMetadataRevisionAndEventTogether() throws Exception {
        assertThrows(IllegalStateException.class, () -> new TransactionTemplate(manager).execute(status -> {
            items.updateById(new Item().setId(1L).setName("must rollback"));
            throw new IllegalStateException("injected later failure");
        }));
        assertEquals("original", jdbc.queryForObject("SELECT name FROM item WHERE id=1", String.class));
        assertEquals(0, fixture.scalar("SELECT catalog_revision FROM item WHERE id=1"));
        assertEquals(0, fixture.scalar("SELECT COUNT(*) FROM connector_outbox"));
    }

    @Test void catalogEventsPreserveGlobalXidAndStayPending() throws Exception {
        RootContext.bind("test-global-xid");
        try { items.updateById(new Item().setId(1L).setStatus(2)); }
        finally { RootContext.unbind(); }
        assertEquals(1, fixture.scalar("SELECT COUNT(*) FROM connector_outbox"));
        assertEquals("test-global-xid", jdbc.queryForObject("SELECT global_xid FROM connector_outbox", String.class));
        assertEquals("PENDING", jdbc.queryForObject("SELECT status FROM connector_outbox", String.class));
    }

    @Test void repeatedDeleteProducesOneTombstoneAndCannotBeResurrected() throws Exception {
        assertTrue(items.removeById(1L)); assertTrue(items.removeById(1L));
        assertEquals(1, fixture.scalar("SELECT catalog_revision FROM item WHERE id=1"));
        assertEquals(1, fixture.scalar("SELECT COUNT(*) FROM connector_outbox"));
        assertThrows(BadRequestException.class, () -> items.updateById(new Item().setId(1L).setStatus(1)));
        assertEquals(3, fixture.scalar("SELECT status FROM item WHERE id=1"));
    }

    @Test void deletingProductDoesNotPreventOriginalOrderRestoration() throws Exception {
        var commands = new InventoryCommandService(jdbc, manager);
        commands.execute(command("order:900", "DEDUCT")); items.removeById(1L);
        var restore = command("cancel:900", "RESTORE"); restore.setOriginalOperationKey("order:900");
        commands.execute(restore); commands.execute(restore);
        assertEquals(5, fixture.scalar("SELECT stock FROM sku WHERE id=101"));
        assertEquals(9, fixture.scalar("SELECT stock FROM item WHERE id=1"));
        assertEquals(3, fixture.scalar("SELECT status FROM item WHERE id=1"));
        assertThrows(IllegalArgumentException.class, () -> commands.execute(command("order:901", "DEDUCT")));
    }

    @Test void creationCannotIntroduceStockOutsideSkuLedger() throws Exception {
        assertThrows(BadRequestException.class, () -> items.save(new Item().setId(2L).setCreater(7L)
                .setItemType(1).setStock(20).setStatus(1).setCategory("非穿搭测试")));
        assertEquals(0, fixture.scalar("SELECT COUNT(*) FROM item WHERE id=2"));
        assertTrue(items.save(new Item().setId(2L).setCreater(7L).setItemType(1).setStock(0)
                .setStatus(2).setCategory("非穿搭测试")));
        assertEquals(1, fixture.scalar("SELECT catalog_revision FROM item WHERE id=2"));
        assertEquals(1, fixture.scalar("SELECT COUNT(*) FROM connector_outbox WHERE resource_id='2'"));
    }

    @Test void invalidStatusAndStaleStockEchoCannotMutateProduct() throws Exception {
        assertThrows(BadRequestException.class, () -> items.updateById(new Item().setId(1L).setStatus(99)));
        assertThrows(BadRequestException.class, () -> items.updateById(new Item().setId(1L).setStock(10)));
        assertEquals(1, fixture.scalar("SELECT status FROM item WHERE id=1"));
        assertEquals(9, fixture.scalar("SELECT stock FROM item WHERE id=1"));
        assertEquals(0, fixture.scalar("SELECT COUNT(*) FROM connector_outbox"));
    }

    @Test void normalStockRejectsLegacyWrites() throws Exception {
        assertThrows(BadRequestException.class,()->items.updateById(new Item().setId(1L).setStock(99).setItemType(2)));
        assertThrows(BadRequestException.class,()->items.adjustStock(1L,99));
        var line=new com.hmall.api.dto.OrderDetailDTO().setItemId(1L).setNum(1);
        assertThrows(BadRequestException.class,()->items.deductStock(java.util.List.of(line)));
        assertThrows(BadRequestException.class,()->items.restoreStock(java.util.List.of(line)));
        assertEquals(9, fixture.scalar("SELECT stock FROM item WHERE id=1"));
    }

    @Test void deletedProductIsNotReturnedByConsumerPage() {
        items.removeById(1L);
        var controller = consumerController();
        assertTrue(controller.queryItemByPage(new PageQuery()).getList().isEmpty());
    }

    @Test void deletedProductIsNotReturnedByConsumerDetail() {
        items.removeById(1L);
        var controller = consumerController();
        assertNull(controller.queryItemById(1L));
    }

    @Test void deletedProductIsNotReturnedByBatchConsumerLookup() {
        items.removeById(1L);
        assertTrue(items.queryItemByIds(Collections.singletonList(1L)).isEmpty());
    }

    @Test void tombstoneFilterDoesNotTreatNullStatusDifferentlyAcrossConsumerReads() throws Exception {
        // The actual legacy item schema permits NULL; only status=3 is a deletion marker.
        fixture.execute("ALTER TABLE item MODIFY status INT NULL; UPDATE item SET status=NULL WHERE id=1");
        var controller = consumerController();
        assertEquals(1, controller.queryItemByPage(new PageQuery()).getList().size());
        assertNotNull(controller.queryItemById(1L));
        assertEquals(1, items.queryItemByIds(Collections.singletonList(1L)).size());
    }

    @Test void missingMerchantAndFailedEventWriteRollBackProductChanges() throws Exception {
        assertThrows(BadRequestException.class, () -> items.save(new Item().setStock(0).setStatus(2)));
        assertEquals(1, fixture.scalar("SELECT COUNT(*) FROM item"));
        fixture.execute("DROP TABLE connector_outbox");
        assertThrows(org.springframework.dao.DataAccessException.class,
                () -> items.updateById(new Item().setId(1L).setName("must rollback")));
        assertEquals("original", jdbc.queryForObject("SELECT name FROM item WHERE id=1", String.class));
        assertEquals(0, fixture.scalar("SELECT catalog_revision FROM item WHERE id=1"));
    }

    @Test void missingProductCannotCreateOrphanEavAttributes() throws Exception {
        var dto = new ItemDTO(); dto.setMaterial("wool");
        assertThrows(BadRequestException.class, () -> items.updateItemWithEav(new Item().setId(999L).setName("ghost"), dto));
        assertEquals(0, fixture.scalar("SELECT COUNT(*) FROM spu_attr_value WHERE spu_id=999"));
        assertEquals(0, fixture.scalar("SELECT COUNT(*) FROM connector_outbox"));
    }

    @Test void eavFailureRollsBackProductRevisionEventAndOriginalAttributes() throws Exception {
        fixture.execute("ALTER TABLE spu_attr_value ADD CONSTRAINT ck_blocked_value CHECK (value <> 'blocked')");
        var dto = new ItemDTO(); dto.setMaterial("blocked");
        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> items.updateItemWithEav(new Item().setId(1L).setName("must rollback"), dto));
        Throwable cause = org.springframework.core.NestedExceptionUtils.getMostSpecificCause(failure);
        assertTrue(cause instanceof java.sql.SQLException);
        assertTrue(cause.getMessage().contains("ck_blocked_value"));
        assertEquals("original", jdbc.queryForObject("SELECT name FROM item WHERE id=1", String.class));
        assertEquals("cotton", jdbc.queryForObject("SELECT value FROM spu_attr_value WHERE spu_id=1", String.class));
        assertEquals(0, fixture.scalar("SELECT catalog_revision FROM item WHERE id=1"));
        assertEquals(0, fixture.scalar("SELECT COUNT(*) FROM connector_outbox"));
    }

    @Test void metadataWaitsForDeductionAndRejectsItsStaleStockEcho() throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        var pending = new AtomicReference<Future<Boolean>>();
        String schema = fixture.db.getCatalog();
        var observer = new JdbcTemplate(fixture.newDataSource());
        try {
            new TransactionTemplate(manager).execute(status -> {
                new InventoryCommandService(jdbc, manager).execute(command("order:concurrent", "DEDUCT"));
                pending.set(executor.submit(() -> items.updateById(new Item().setId(1L).setName("stale form").setStock(9))));
                // Observe an actual blocked MySQL statement, not an assumed scheduling delay.
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                boolean blocked = false;
                while (System.nanoTime() < deadline) {
                    Integer waiting = observer.queryForObject("SELECT COUNT(*) FROM performance_schema.data_lock_waits w "
                            + "JOIN performance_schema.data_locks l ON l.ENGINE_LOCK_ID=w.REQUESTING_ENGINE_LOCK_ID "
                            + "WHERE l.OBJECT_SCHEMA=? AND l.OBJECT_NAME='item'", Integer.class, schema);
                    if (waiting != null && waiting > 0) { blocked = true; break; }
                    try { Thread.sleep(25); }
                    catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt(); throw new IllegalStateException(interrupted);
                    }
                }
                assertTrue(blocked, () -> "metadata must contend with the real deduction transaction; done="
                        + pending.get().isDone() + "; transactions=" + observer.queryForList(
                                "SELECT trx_mysql_thread_id,trx_state,trx_query FROM information_schema.innodb_trx")
                        + "; processes=" + observer.queryForList("SELECT ID,DB,STATE,INFO FROM information_schema.processlist WHERE DB=?", schema));
                return null;
            });
            ExecutionException failure = assertThrows(ExecutionException.class, () -> pending.get().get(15, TimeUnit.SECONDS));
            assertTrue(failure.getCause() instanceof BadRequestException);
            assertEquals(7, fixture.scalar("SELECT stock FROM item WHERE id=1"));
            assertEquals(3, fixture.scalar("SELECT stock FROM sku WHERE id=101"));
            assertEquals("original", jdbc.queryForObject("SELECT name FROM item WHERE id=1", String.class));
            assertEquals(0, fixture.scalar("SELECT catalog_revision FROM item WHERE id=1"));
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS));
        }
    }

    private ItemController consumerController() {
        var controller = new ItemController(items, mock(FileStorageStrategy.class), mock(CacheClient.class));
        ReflectionTestUtils.setField(controller,"legacyAdjustment",new InventoryLegacyAdjustmentService(jdbc,new InventoryCommandService(jdbc,manager)));
        return controller;
    }

    @Test void actualDetailAopUsesVersionCacheAndPendingHttpRemains503WithGlobalAdvice() throws Exception {
        String port=System.getenv("ZMALL_TEST_REDIS_PORT");assertNotNull(port,"Dedicated Redis test port required");
        var connection=new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory("127.0.0.1",Integer.parseInt(port));connection.afterPropertiesSet();
        var redis=new StringRedisTemplate(connection);var metrics=new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var backend=new com.hmall.item.cache.RedisItemCacheBackend(redis,new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules());
        var cache=new com.hmall.item.cache.VersionedItemCache(new com.hmall.item.cache.ItemCacheSource(jdbc,manager,items,xid->com.hmall.common.connector.GlobalCommitVerifier.CommitState.UNKNOWN),backend,metrics);
        var hot=new com.hmall.common.hotkey.HotKeyCacheAspect(redis);
        ReflectionTestUtils.setField(hot,"policies",java.util.List.of(new com.hmall.item.cache.ItemCachePolicy(jdbc,cache,backend,metrics)));
        var proxy=new org.springframework.aop.aspectj.annotation.AspectJProxyFactory(consumerController());proxy.addAspect(hot);
        ItemController controller=proxy.getProxy();String first=jdbc.queryForObject("SELECT version_token FROM item_detail_cache_state WHERE item_id=1",String.class);
        String second=null;
        try {
            jdbc.update("UPDATE item SET price=1000 WHERE id=1");assertEquals(1000,controller.queryItemById(1L).getPrice());
            assertEquals(1000,controller.queryItemById(1L).getPrice());
            items.updateById(new Item().setId(1L).setPrice(1200));
            second=jdbc.queryForObject("SELECT version_token FROM item_detail_cache_state WHERE item_id=1",String.class);
            assertEquals(1200,controller.queryItemById(1L).getPrice());
            jdbc.update("INSERT INTO item_detail_cache_event(event_id,item_id,after_token,global_xid) VALUES(?,1,?,'unknown')",java.util.UUID.randomUUID().toString(),second);
            var http=MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new com.hmall.common.advice.CommonExceptionAdvice()).build();
            http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/items/1"))
                    .andExpect(status().isServiceUnavailable()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("ITEM_STATE_UNCONFIRMED"));
        }finally{redis.delete("cache:item:v2:1:"+first);if(second!=null)redis.delete("cache:item:v2:1:"+second);redis.delete("cache:item:1");connection.destroy();}
    }

    @Test void genericHotKeyAspectWithoutPolicyStillEmitsViewEvents() throws Exception {
        String port=System.getenv("ZMALL_TEST_REDIS_PORT");assertNotNull(port);
        var connection=new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory("127.0.0.1",Integer.parseInt(port));connection.afterPropertiesSet();
        var redis=new StringRedisTemplate(connection);redis.delete("cache:item:1");
        var received=new java.util.ArrayList<com.hmall.api.dto.UserBehaviorMessage>();
        var rabbit=mock(RabbitMqHelper.class);org.mockito.Mockito.doAnswer(call->{received.add(call.getArgument(2));return null;})
                .when(rabbit).sendMessage(org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.any());
        var users=mock(com.hmall.api.client.UserClient.class);
        var target=consumerController();
        var proxy=new org.springframework.aop.aspectj.annotation.AspectJProxyFactory(target);
        proxy.addAspect(new com.hmall.item.aspect.ItemViewBehaviorAspect(rabbit,users));
        proxy.addAspect(new com.hmall.common.hotkey.HotKeyCacheAspect(redis));ItemController controller=proxy.getProxy();
        try {
            jdbc.execute("DROP TABLE item_detail_cache_delivery,item_detail_cache_event,item_detail_cache_state");
            jdbc.update("UPDATE item SET price=1000 WHERE id=1");UserContext.setUser(20L);
            assertEquals(1000,controller.queryItemById(1L).getPrice());jdbc.update("UPDATE item SET price=1200 WHERE id=1");
            assertEquals(1000,controller.queryItemById(1L).getPrice());assertEquals(2,received.size());
            assertEquals(1L,received.get(1).getItemId());
        }finally{UserContext.removeUser();redis.delete("cache:item:1");connection.destroy();}
    }

    @Test void durableInvalidatorUsesRealRedisAndDoesNotDeleteTheNewDetailVersion() throws Exception {
        String port=System.getenv("ZMALL_TEST_REDIS_PORT");assertNotNull(port);
        var connection=new org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory("127.0.0.1",Integer.parseInt(port));connection.afterPropertiesSet();
        var redis=new StringRedisTemplate(connection);var metrics=new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var backend=new com.hmall.item.cache.RedisItemCacheBackend(redis,new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules());
        var cache=new com.hmall.item.cache.VersionedItemCache(new com.hmall.item.cache.ItemCacheSource(jdbc,manager,items,xid->com.hmall.common.connector.GlobalCommitVerifier.CommitState.UNKNOWN),backend,metrics);
        String before=jdbc.queryForObject("SELECT version_token FROM item_detail_cache_state WHERE item_id=1",String.class);String after=null;
        try {
            jdbc.update("UPDATE item SET price=1000 WHERE id=1");assertEquals(1000,cache.get(1).getPrice());
            items.updateById(new Item().setId(1L).setPrice(1200));after=jdbc.queryForObject("SELECT version_token FROM item_detail_cache_state WHERE item_id=1",String.class);
            assertEquals(1200,cache.get(1).getPrice());assertNotNull(redis.opsForValue().get("cache:item:v2:1:"+before));
            redis.opsForValue().set("cache:item:1","stale legacy");
            var worker=new com.hmall.item.cache.ItemCacheInvalidator(jdbc,manager,xid->com.hmall.common.connector.GlobalCommitVerifier.CommitState.UNKNOWN,backend::invalidate,metrics);
            assertEquals(1,worker.runBatch(100));assertEquals(0,worker.runBatch(100));
            assertNull(redis.opsForValue().get("cache:item:v2:1:"+before));assertNull(redis.opsForValue().get("cache:item:1"));
            assertNotNull(redis.opsForValue().get("cache:item:v2:1:"+after));assertEquals(1200,cache.get(1).getPrice());
            assertEquals(1,fixture.scalar("SELECT COUNT(*) FROM item_detail_cache_delivery WHERE status='DELIVERED' AND commit_proven=TRUE"));
        }finally{redis.delete("cache:item:v2:1:"+before);if(after!=null)redis.delete("cache:item:v2:1:"+after);redis.delete("cache:item:1");connection.destroy();}
    }

    @Test void genericProductUpdatesCannotBypassInventoryBoundary() throws Exception {
        assertThrows(BadRequestException.class, () -> items.update(new LambdaUpdateWrapper<Item>()
                .eq(Item::getId, 1L).set(Item::getStock, 999)));
        assertThrows(BadRequestException.class, () -> items.lambdaUpdate().eq(Item::getId, 1L).set(Item::getStock, 999).update());
        assertThrows(BadRequestException.class, () -> items.updateBatchById(Collections.singletonList(new Item().setId(1L).setStock(999))));
        assertThrows(BadRequestException.class, () -> items.saveOrUpdate(new Item().setId(1L).setStock(999)));
        assertEquals(9, fixture.scalar("SELECT stock FROM item WHERE id=1"));
    }

    @Test void genericProductDeletesCannotEraseInventoryIdentity() throws Exception {
        assertThrows(BadRequestException.class, () -> items.removeByIds(Collections.singletonList(1L)));
        assertThrows(BadRequestException.class, () -> items.removeByMap(Collections.singletonMap("id", 1L)));
        assertEquals(1, fixture.scalar("SELECT COUNT(*) FROM item WHERE id=1"));
    }

    @Test void seckillAdjustmentKeepsItsSeparateLegacyPath() throws Exception {
        fixture.execute("UPDATE item SET item_type=2 WHERE id=1");
        items.adjustStock(1L, 20);
        assertEquals(20, fixture.scalar("SELECT stock FROM item WHERE id=1"));
        assertEquals(5, fixture.scalar("SELECT stock FROM sku WHERE id=101"));
        assertEquals(0, fixture.scalar("SELECT COUNT(*) FROM inventory_movement"));
    }

    @Test void oldAdjustmentHttpRequiresVersionAndKeyThenWritesSingleSkuLedger() throws Exception {
        fixture.execute("DELETE FROM sku WHERE id=102");UserContext.setUser(7L);
        var http=MockMvcBuilders.standaloneSetup(consumerController()).build();
        String route="/items/admin/stock/adjust/1";
        assertDoesNotThrow(()->http.perform(put(route).param("targetStock","10").param("expectedRevision","0")
                .header("Idempotency-Key","adjust1"))).andExpect(status().isOk());
        http.perform(put(route).param("targetStock","10").param("expectedRevision","0").header("Idempotency-Key","adjust1"))
                .andExpect(status().isOk());
        assertEquals(10,fixture.scalar("SELECT stock FROM sku WHERE id=101"));
        assertEquals(10,fixture.scalar("SELECT stock FROM item WHERE id=1"));
        assertEquals(1,fixture.scalar("SELECT COUNT(*) FROM inventory_movement"));
        http.perform(put(route).param("targetStock","12").param("expectedRevision","0").header("Idempotency-Key","adjust2"))
                .andExpect(status().isConflict());
        http.perform(put(route).param("targetStock","12")).andExpect(status().isBadRequest());
        fixture.execute("INSERT INTO sku(id,spu_id,stock,status,is_default,revision) VALUES(102,1,0,0,0,0)");
        http.perform(put(route).param("targetStock","10").param("expectedRevision","0").header("Idempotency-Key","adjust1"))
                .andExpect(status().isOk());
        http.perform(put(route).param("targetStock","12").param("expectedRevision","1").header("Idempotency-Key","adjust3"))
                .andExpect(status().isBadRequest());
        assertEquals(1,fixture.scalar("SELECT COUNT(*) FROM inventory_movement"));
    }

    private InventoryCommandDTO command(String key, String type) {
        var line = new InventoryCommandLineDTO();
        line.setItemId(1L); line.setSkuId(101L); line.setOrderLineRef("900:101"); line.setNum(2);
        var command = new InventoryCommandDTO(); command.setOperationKey(key); command.setOperationType(type);
        command.setLines(Collections.singletonList(line)); return command;
    }
}
