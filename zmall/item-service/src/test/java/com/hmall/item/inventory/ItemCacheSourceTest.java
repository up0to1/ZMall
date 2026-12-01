package com.hmall.item.inventory;

import com.hmall.api.dto.ItemDTO;
import com.hmall.item.cache.*;
import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import com.hmall.item.domain.po.Item;
import com.hmall.item.service.IItemService;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ItemCacheSourceTest {
    private MysqlFixture fixture;private JdbcTemplate jdbc;private ItemCacheSource source;
    private Runnable afterProductRead=()->{};
    private final AtomicReference<CommitState> decision=new AtomicReference<>(CommitState.PENDING);
    @BeforeEach void setup() throws Exception {
        fixture=MysqlFixture.open();fixture.seedLegacy();fixture.migrate();fixture.prepareCacheBaseline();
        fixture.execute("ALTER TABLE item ADD name VARCHAR(200),ADD price INT DEFAULT 1000");
        fixture.execute("CREATE TABLE source_attrs(item_id BIGINT PRIMARY KEY,material VARCHAR(100));INSERT INTO source_attrs VALUES(1,'cotton')");
        jdbc=new JdbcTemplate(fixture.newDataSource());IItemService items=mock(IItemService.class);
        when(items.getById(anyLong())).thenAnswer(call->{var row=jdbc.queryForObject("SELECT id,status,price,name FROM item WHERE id=?",(rs,n)->
                new Item().setId(rs.getLong(1)).setStatus(rs.getInt(2)).setPrice(rs.getInt(3)).setName(rs.getString(4)),call.getArgument(0,Long.class));
            afterProductRead.run();return row;});
        doAnswer(call->{ItemDTO dto=call.getArgument(0);dto.setMaterial(jdbc.queryForObject("SELECT material FROM source_attrs WHERE item_id=?",String.class,dto.getId()));return null;})
                .when(items).fillEavAttrs(any(ItemDTO.class));
        source=new ItemCacheSource(jdbc,new DataSourceTransactionManager(jdbc.getDataSource()),items,xid->decision.get());
    }
    @AfterEach void cleanup() throws Exception {if(fixture!=null)fixture.close();}
    private String token(){return jdbc.queryForObject("SELECT version_token FROM item_detail_cache_state WHERE item_id=1",String.class);}
    private String pendingEvent(String xid){String id=UUID.randomUUID().toString();jdbc.update(
            "INSERT INTO item_detail_cache_event(event_id,item_id,after_token,global_xid) VALUES(?,1,?,?)",id,token(),xid);return id;}

    @Test void allVisibleUnprovenGlobalChangesMustBeCommitted() {
        pendingEvent("old-unresolved");pendingEvent(null);
        for(CommitState state:new CommitState[]{CommitState.PENDING,CommitState.UNKNOWN,CommitState.ROLLED_BACK}) {
            decision.set(state);assertFalse(source.head(1).confirmed);assertNull(source.load(1).value);
        }
        decision.set(CommitState.COMMITTED);assertTrue(source.head(1).confirmed);assertEquals(1000,source.load(1).value.getPrice());
    }
    @Test void persistedCommitProofSurvivesVerifierUnavailability() {
        String event=pendingEvent("committed");jdbc.update("INSERT INTO item_detail_cache_delivery(event_id,commit_proven) VALUES(?,TRUE)",event);
        decision.set(CommitState.UNKNOWN);assertTrue(source.head(1).confirmed);
    }
    @Test void baselineUnknownTypeAndMissingProductHaveDifferentMeanings() {
        jdbc.update("DELETE FROM item_detail_cache_state WHERE item_id=1");assertFalse(source.head(1).confirmed);
        assertFalse(source.head(999).exists);assertTrue(source.head(999).confirmed);
        jdbc.update("INSERT INTO item_detail_cache_state(item_id,version_token) VALUES(1,?)",UUID.randomUUID().toString());
        jdbc.update("UPDATE item SET item_type=2 WHERE id=1");assertFalse(source.head(1).confirmed);
    }
    @Test void tombstoneStillChecksPendingProofAndThenReturnsVersionedNull() {
        pendingEvent("deleting");jdbc.update("UPDATE item SET status=3 WHERE id=1");assertFalse(source.head(1).confirmed);
        decision.set(CommitState.COMMITTED);var result=source.load(1);assertTrue(result.head.confirmed);assertNotNull(result.head.token);assertNull(result.value);
    }
    @Test void sourceIsNotAllowedToPublishAnExistingWriteOrGlobalTransaction() {
        io.seata.core.context.RootContext.bind("uncommitted-caller");
        try{assertThrows(ItemStateUnconfirmedException.class,()->source.load(1));}
        finally{io.seata.core.context.RootContext.unbind();}
        var tx=new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        assertThrows(ItemStateUnconfirmedException.class,()->tx.execute(s->source.load(1)));
    }
    @Test void tokenBodyAndEavAreReadFromOneRepeatableSnapshot() {
        String before=token();String next=UUID.randomUUID().toString();
        afterProductRead=()->{try{fixture.execute("UPDATE item SET price=1200 WHERE id=1;UPDATE source_attrs SET material='linen';"
                + "UPDATE item_detail_cache_state SET version_token='"+next+"' WHERE item_id=1");}
            catch(Exception e){throw new IllegalStateException(e);}};
        var loaded=source.load(1);assertEquals(before,loaded.head.token);assertEquals(1000,loaded.value.getPrice());
        assertEquals("cotton",loaded.value.getMaterial());assertEquals(next,source.head(1).token);
    }
    @Test void failureToOpenTheSnapshotTransactionIsAlsoAServiceUnavailable() {
        var unavailable=new org.springframework.jdbc.datasource.AbstractDataSource(){
            @Override public java.sql.Connection getConnection()throws java.sql.SQLException{throw new java.sql.SQLException("Test database unavailable");}
            @Override public java.sql.Connection getConnection(String user,String password)throws java.sql.SQLException{return getConnection();}
        };
        var broken=new ItemCacheSource(new JdbcTemplate(unavailable),new DataSourceTransactionManager(unavailable),mock(IItemService.class),xid->CommitState.UNKNOWN);
        assertThrows(ItemStateUnconfirmedException.class,()->broken.head(1));assertThrows(ItemStateUnconfirmedException.class,()->broken.load(1));
    }
}
