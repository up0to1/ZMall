package com.hmall.item.inventory;

import com.hmall.item.cache.ItemCacheVersionWriter;
import io.seata.core.context.RootContext;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

class ItemCacheVersionWriterTest {
    private MysqlFixture fixture;private JdbcTemplate jdbc;private TransactionTemplate tx;private ItemCacheVersionWriter writer;
    @BeforeEach void setup() throws Exception {
        fixture=MysqlFixture.open();fixture.seedLegacy();fixture.migrate();
        fixture.applyMigration("007_item_detail_cache.sql");
        var source=fixture.newDataSource();jdbc=new JdbcTemplate(source);tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        writer=new ItemCacheVersionWriter(jdbc);
        jdbc.update("INSERT INTO item_detail_cache_state(item_id,version_token) VALUES(1,?)","00000000-0000-0000-0000-000000000001");
    }
    @AfterEach void cleanup() throws Exception {RootContext.unbind();if(fixture!=null)fixture.close();}
    private String token(){return jdbc.queryForObject("SELECT version_token FROM item_detail_cache_state WHERE item_id=1",String.class);}
    @Test void versionAndImmutableEventCommitWithOriginalXid() {
        RootContext.bind("test-global-xid");String original=token();String result=tx.execute(s->writer.record(1,false));
        assertNotEquals(original,result);assertEquals(result,token());
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM item_detail_cache_event",Integer.class));
        assertEquals(original,jdbc.queryForObject("SELECT before_token FROM item_detail_cache_event",String.class));
        assertEquals(result,jdbc.queryForObject("SELECT after_token FROM item_detail_cache_event",String.class));
        assertEquals("test-global-xid",jdbc.queryForObject("SELECT global_xid FROM item_detail_cache_event",String.class));
    }
    @Test void rollbackKeepsQuantityTokenAndEventsTogether() {
        String original=token();tx.execute(s->{jdbc.update("UPDATE item SET stock=7 WHERE id=1");writer.record(1,false);s.setRollbackOnly();return null;});
        assertEquals(original,token());assertEquals(8,jdbc.queryForObject("SELECT stock FROM item WHERE id=1",Integer.class));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM item_detail_cache_event",Integer.class));
    }
    @Test void rolledBackTokenCannotBeReusedByNextTransaction() {
        String rolledBack=tx.execute(s->{String value=writer.record(1,false);s.setRollbackOnly();return value;});
        String committed=tx.execute(s->writer.record(1,false));assertNotEquals(rolledBack,committed);
    }
    @Test void missingBaselineFailsExceptForExplicitCreation() {
        jdbc.update("DELETE FROM item_detail_cache_state WHERE item_id=1");
        assertThrows(IllegalStateException.class,()->tx.execute(s->writer.record(1,false)));
        String created=tx.execute(s->writer.record(1,true));assertEquals(created,token());
        assertNull(jdbc.queryForObject("SELECT before_token FROM item_detail_cache_event",String.class));
    }
    @Test void transactionAndExistingParentAreRequired() {
        assertThrows(IllegalStateException.class,()->writer.record(1,false));
        assertThrows(IllegalArgumentException.class,()->tx.execute(s->writer.record(999,true)));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM item_detail_cache_event",Integer.class));
    }
    @Test void eventFailureRollsBackVersionAndBusinessWrite() {
        String original=token();jdbc.execute("ALTER TABLE item_detail_cache_event ADD CONSTRAINT fail_cache_event CHECK(item_id <> 1)");
        assertThrows(org.springframework.dao.DataAccessException.class,()->tx.execute(s->{
            jdbc.update("UPDATE item SET stock=7 WHERE id=1");return writer.record(1,false);
        }));
        assertEquals(original,token());assertEquals(8,jdbc.queryForObject("SELECT stock FROM item WHERE id=1",Integer.class));
    }
    @Test void migrationReplaysWithoutErasingBaselineOrChangingStock() throws Exception {
        String original=token();fixture.applyMigration("007_item_detail_cache.sql");assertEquals(original,token());
        assertEquals(8,jdbc.queryForObject("SELECT stock FROM item WHERE id=1",Integer.class));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM item_detail_cache_delivery",Integer.class));
    }
}
