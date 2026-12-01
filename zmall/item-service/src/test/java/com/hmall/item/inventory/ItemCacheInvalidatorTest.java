package com.hmall.item.inventory;

import com.hmall.item.cache.*;
import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class ItemCacheInvalidatorTest {
    private MysqlFixture fixture;private JdbcTemplate jdbc;private DataSourceTransactionManager manager;
    private final Set<String> values=new HashSet<>();private final AtomicReference<CommitState> decision=new AtomicReference<>(CommitState.PENDING);
    private final SimpleMeterRegistry metrics=new SimpleMeterRegistry();
    @BeforeEach void setup() throws Exception {
        fixture=MysqlFixture.open();fixture.seedLegacy();fixture.migrate();fixture.prepareCacheBaseline();
        jdbc=new JdbcTemplate(fixture.newDataSource());manager=new DataSourceTransactionManager(jdbc.getDataSource());
    }
    @AfterEach void cleanup() throws Exception {if(fixture!=null)fixture.close();}
    private String event(String xid,long item) {
        String id=UUID.randomUUID().toString();jdbc.update("INSERT INTO item_detail_cache_event(event_id,item_id,before_token,after_token,global_xid) VALUES(?,?,?, ?,?)",
                id,item,"before-"+item,"after-"+item,xid);values.add("before-"+item);values.add("after-"+item);return id;
    }
    private ItemCacheInvalidator worker(ItemCacheInvalidator.Evictor backend){return new ItemCacheInvalidator(jdbc,manager,xid->decision.get(),backend,metrics);}
    @Test void pendingOrRolledBackVisibleFactsNeverEvictOrAlterProducerRows() {
        String id=event("pending",1);var before=jdbc.queryForMap("SELECT * FROM item_detail_cache_event WHERE event_id=?",id);
        var worker=worker((item,token)->values.remove(token));
        for(CommitState state:new CommitState[]{CommitState.PENDING,CommitState.UNKNOWN,CommitState.ROLLED_BACK}) {
            decision.set(state);jdbc.update("UPDATE item_detail_cache_delivery SET next_attempt_at=NOW(6)");assertEquals(0,worker.runBatch(100));
            assertTrue(values.contains("before-1"));assertEquals(before,jdbc.queryForMap("SELECT * FROM item_detail_cache_event WHERE event_id=?",id));
        }
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM item_detail_cache_delivery WHERE commit_proven=TRUE",Integer.class));
    }
    @Test void confirmedCommitEvictsOnceAndPersistsConsumerCompletion() {
        String id=event("committed",1);decision.set(CommitState.COMMITTED);var worker=worker((item,token)->values.remove(token));
        assertEquals(1,worker.runBatch(100));assertFalse(values.contains("before-1"));assertTrue(values.contains("after-1"));
        assertEquals(0,worker.runBatch(100));assertEquals("DELIVERED",jdbc.queryForObject("SELECT status FROM item_detail_cache_delivery WHERE event_id=?",String.class,id));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM item_detail_cache_event",Integer.class));
    }
    @Test void redisFailureRetainsProvenCommitAndRetrySurvivesVerifierOutage() {
        event("committed",1);decision.set(CommitState.COMMITTED);
        assertEquals(0,worker((item,token)->{throw new IllegalStateException("Redis unavailable");}).runBatch(100));
        assertTrue(values.contains("before-1"));assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM item_detail_cache_delivery WHERE commit_proven=TRUE AND status='PENDING'",Integer.class));
        jdbc.update("UPDATE item_detail_cache_delivery SET next_attempt_at=NOW(6)");decision.set(CommitState.UNKNOWN);
        assertEquals(1,worker((item,token)->values.remove(token)).runBatch(100));assertFalse(values.contains("before-1"));
    }
    @Test void uncertainEventDoesNotBlockAnotherProductsLocalCommit() {
        event("unknown",1);event(null,2);decision.set(CommitState.UNKNOWN);
        assertEquals(1,worker((item,token)->values.remove(token)).runBatch(100));
        assertTrue(values.contains("before-1"));assertFalse(values.contains("before-2"));assertTrue(values.contains("after-2"));
    }
    @Test void lossOfConsumerAcknowledgmentReplaysEvictionWithoutChangingSourceFacts() {
        event(null,1);jdbc.execute("ALTER TABLE item_detail_cache_delivery ADD CONSTRAINT fail_ack CHECK(status <> 'DELIVERED')");
        assertEquals(0,worker((item,token)->values.remove(token)).runBatch(100));assertFalse(values.contains("before-1"));
        jdbc.execute("ALTER TABLE item_detail_cache_delivery DROP CHECK fail_ack");jdbc.update("UPDATE item_detail_cache_delivery SET next_attempt_at=NOW(6)");
        assertEquals(1,worker((item,token)->values.remove(token)).runBatch(100));assertTrue(values.contains("after-1"));
    }
}
