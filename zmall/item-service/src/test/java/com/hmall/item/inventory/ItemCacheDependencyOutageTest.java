package com.hmall.item.inventory;

import com.hmall.item.cache.*;
import com.hmall.item.domain.po.Item;
import com.hmall.item.service.IItemService;
import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.*;
import java.net.*;
import java.time.Duration;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Run explicitly, only after stopping the dedicated TC and Redis and verifying no active transactions. */
class ItemCacheDependencyOutageTest {
    @Test void realTcAndRedisOutageKeepsJournalProvenReadsAndDurableEvictionRetries() throws Exception {
        assertEquals("true",System.getenv("ZMALL_TEST_DEPENDENCIES_OFFLINE"),"Explicit isolated outage gate required");
        String configuredPort=System.getenv("ZMALL_TEST_REDIS_PORT");assertNotNull(configuredPort,"Dedicated Redis mapping required");
        int redisPort=Integer.parseInt(configuredPort);assertTrue(redisPort>1024&&redisPort<=65535);
        for(int port:new int[]{18091,redisPort})try(var socket=new Socket()){
            assertThrows(java.io.IOException.class,()->socket.connect(new InetSocketAddress("127.0.0.1",port),500));
        }
        try(var fixture=MysqlFixture.open()){
            fixture.seedLegacy();fixture.migrate();fixture.prepareCacheBaseline();
            var jdbc=new JdbcTemplate(fixture.newDataSource());var manager=new DataSourceTransactionManager(jdbc.getDataSource());
            var tc=new JdbcTemplate(new DriverManagerDataSource("jdbc:mysql://127.0.0.1:33077/zmall_test_tc_journal_20261014?useSSL=false&allowPublicKeyRetrieval=true",
                    "root",System.getenv("ZMALL_TEST_MYSQL_PASSWORD")));
            assertEquals(0,tc.queryForObject("SELECT COUNT(*) FROM global_table",Integer.class));
            String xid=tc.queryForObject("SELECT xid FROM mallwork_global_decision WHERE decision='COMMITTED' AND seata_status IN (8,9) LIMIT 1",String.class);
            var journal=new ItemCacheJournal(tc.getDataSource());
            var verifier=new ItemCacheCommitVerifier(()->{throw new IllegalStateException("TC really offline; no RPC needed with a positive journal proof");},journal::status);
            assertEquals(CommitState.COMMITTED,verifier.status(xid));
            String token=jdbc.queryForObject("SELECT version_token FROM item_detail_cache_state WHERE item_id=1",String.class);
            String event=UUID.randomUUID().toString();jdbc.update("INSERT INTO item_detail_cache_event(event_id,item_id,before_token,after_token,global_xid) VALUES(?,1,?,?,?)",event,UUID.randomUUID().toString(),token,xid);
            IItemService items=mock(IItemService.class);
            when(items.getById(1L)).thenAnswer(call->jdbc.queryForObject("SELECT id,stock,status FROM item WHERE id=1",(rs,n)->new Item().setId(rs.getLong(1)).setStock(rs.getInt(2)).setStatus(rs.getInt(3)).setPrice(1000)));
            var factory=new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1",redisPort),LettuceClientConfiguration.builder()
                    .commandTimeout(Duration.ofMillis(250)).shutdownTimeout(Duration.ZERO).build());factory.afterPropertiesSet();
            try{
                var metrics=new SimpleMeterRegistry();var backend=new RedisItemCacheBackend(new StringRedisTemplate(factory),new com.fasterxml.jackson.databind.ObjectMapper());
                var cache=new VersionedItemCache(new ItemCacheSource(jdbc,manager,items,verifier),backend,metrics);
                assertEquals(1000,cache.get(1).getPrice());
                assertEquals(1,metrics.get("mallwork.item.cache.events").tag("event","redis_read_failure").counter().count());
                assertEquals(1,metrics.get("mallwork.item.cache.events").tag("event","redis_write_failure").counter().count());
                assertEquals(0,new ItemCacheInvalidator(jdbc,manager,verifier,backend::invalidate,metrics).runBatch(100));
                assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM item_detail_cache_delivery WHERE event_id=? AND commit_proven=TRUE AND status='PENDING' AND attempts=1",Integer.class,event));
                jdbc.update("INSERT INTO item_detail_cache_event(event_id,item_id,after_token,global_xid) VALUES(?,1,?,'unknown-during-outage')",UUID.randomUUID().toString(),token);
                assertThrows(ItemStateUnconfirmedException.class,()->cache.get(1));
            }finally{factory.destroy();}
        }
    }
}
