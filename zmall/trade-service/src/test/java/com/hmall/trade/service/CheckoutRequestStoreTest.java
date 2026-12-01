package com.hmall.trade.service;

import com.hmall.api.dto.OrderDetailDTO;
import com.hmall.trade.domain.dto.OrderFormDTO;
import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import io.seata.core.context.RootContext;
import org.junit.jupiter.api.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real MySQL uniqueness/transactions; terminal decisions are a narrow verifier boundary. */
class CheckoutRequestStoreTest {
    private TradeInventoryFixture db;
    private CheckoutRequestStore store;
    private final Map<String,CommitState> decisions=new ConcurrentHashMap<>();
    private static final String KEY="checkout-test-key-0001";
    @BeforeEach void setup() throws Exception {
        db=new TradeInventoryFixture();db.migrate("005_checkout_requests.sql");
        db.jdbc.execute("CREATE TABLE `order`(id BIGINT PRIMARY KEY,user_id BIGINT,status INT)");
        store=new CheckoutRequestStore(db.jdbc,xid->decisions.getOrDefault(xid,CommitState.UNKNOWN));
    }
    @AfterEach void cleanup() throws Exception {RootContext.unbind();if(db!=null)db.close();}
    private OrderFormDTO form() {
        var f=new OrderFormDTO();f.setPaymentType(3);f.setAddressId(8L);
        f.setDetails(List.of(new OrderDetailDTO().setItemId(1L).setSkuId(101L).setNum(2)));return f;
    }
    private void create(long user,long order,String xid) {
        RootContext.bind(xid);
        try {db.tx.execute(status->{assertNull(store.claim(user,KEY,store.fingerprint(form())));
            db.jdbc.update("INSERT INTO `order` VALUES(?,?,1)",order,user);store.complete(user,KEY,order);return null;});}
        finally {RootContext.unbind();}
    }
    @Test void completedRequestReplaysAcrossStoreRecreationAfterCancellation() {
        create(20,900,"original-xid");decisions.put("original-xid",CommitState.COMMITTED);
        db.jdbc.update("UPDATE `order` SET status=5 WHERE id=900");
        var afterRestart=new CheckoutRequestStore(db.jdbc,xid->decisions.get(xid));
        assertEquals(900L,afterRestart.replay(afterRestart.find(20,KEY),afterRestart.fingerprint(form())));
        assertEquals(1,db.count("SELECT COUNT(*) FROM checkout_request"));
    }
    @Test void everyUnconfirmedTerminalStateBlocksReplay() {
        create(20,900,"original-xid");
        for(CommitState state:List.of(CommitState.PENDING,CommitState.UNKNOWN,CommitState.ROLLED_BACK)) {
            decisions.put("original-xid",state);
            assertEquals(503,assertThrows(CheckoutException.class,()->store.replay(store.find(20,KEY),store.fingerprint(form()))).getCode());
        }
        assertEquals(1,db.count("SELECT COUNT(*) FROM checkout_request"));
    }
    @Test void sameKeyWithChangedAcceptedFieldsConflicts() {
        create(20,900,"original-xid");decisions.put("original-xid",CommitState.COMMITTED);
        for(int field=0;field<7;field++) {
            var changed=form();
            switch(field) {
                case 0:changed.setAddressId(9L);break;
                case 1:changed.setPaymentType(2);break;
                case 2:changed.setCouponId(4L);break;
                case 3:changed.getDetails().get(0).setNum(3);break;
                case 4:changed.setOutfitRecordId(5L);break;
                case 5:changed.setOutfitTaskId("other-task");break;
                case 6:changed.setOutfitIndex(1);break;
            }
            assertEquals(409,assertThrows(CheckoutException.class,()->store.replay(store.find(20,KEY),store.fingerprint(changed))).getCode());
        }
    }
    @Test void equalKeysBelongToDifferentUsers() {
        create(20,900,"one");create(21,901,"two");decisions.put("one",CommitState.COMMITTED);decisions.put("two",CommitState.COMMITTED);
        assertEquals(900L,store.replay(store.find(20,KEY),store.fingerprint(form())));
        assertEquals(901L,store.replay(store.find(21,KEY),store.fingerprint(form())));
        assertNull(store.find(22,KEY));
    }
    @Test void missingOrderOrWrongOwnerNeverReplaysEvenWithCommitProof() {
        create(20,900,"one");decisions.put("one",CommitState.COMMITTED);
        db.jdbc.update("UPDATE `order` SET user_id=21 WHERE id=900");
        assertEquals(503,assertThrows(CheckoutException.class,()->store.replay(store.find(20,KEY),store.fingerprint(form()))).getCode());
        db.jdbc.update("DELETE FROM `order` WHERE id=900");
        assertThrows(CheckoutException.class,()->store.replay(store.find(20,KEY),store.fingerprint(form())));
    }
    @Test void duplicateClaimDoesNotOverwriteOriginalHashOrOrder() {
        create(20,900,"one");decisions.put("one",CommitState.COMMITTED);RootContext.bind("two");
        db.tx.execute(status->{assertEquals(900L,store.replay(store.claim(20,KEY,store.fingerprint(form())),store.fingerprint(form())));return null;});
        assertEquals("one",db.jdbc.queryForObject("SELECT global_xid FROM checkout_request",String.class));
        assertEquals(1,db.count("SELECT COUNT(*) FROM checkout_request"));
    }
    @Test void localRollbackRemovesReservationAndAllowsSameKeyRetry() {
        RootContext.bind("rollback-xid");
        assertThrows(IllegalStateException.class,()->db.tx.execute(status->{store.claim(20,KEY,store.fingerprint(form()));throw new IllegalStateException("rollback");}));
        RootContext.unbind();assertNull(store.find(20,KEY));create(20,900,"retry-xid");
        assertEquals(1,db.count("SELECT COUNT(*) FROM checkout_request"));
    }
    @Test void claimWithoutTransactionOrXidIsRejected() {
        assertThrows(IllegalStateException.class,()->store.claim(20,KEY,store.fingerprint(form())));
        assertThrows(IllegalStateException.class,()->db.tx.execute(status->store.claim(20,KEY,store.fingerprint(form()))));
        assertNull(store.find(20,KEY));
    }
    @Test void invalidRequestKeysAndFormsAreRejectedBeforeReservation() {
        for(String key:Arrays.asList(null,"","short","checkout whitespace 123","a".repeat(129),"中文请求键测试请求键测试123"))
            assertEquals(400,assertThrows(CheckoutException.class,()->store.validateKey(key)).getCode());
        var invalid=form();invalid.getDetails().get(0).setNum(0);
        assertThrows(CheckoutException.class,()->store.fingerprint(invalid));
        assertThrows(CheckoutException.class,()->store.fingerprint(null));
        assertEquals(0,db.count("SELECT COUNT(*) FROM checkout_request"));
    }
    @Test void migrationReplaysWithoutDroppingExistingMapping() throws Exception {
        create(20,900,"one");db.migrate("005_checkout_requests.sql");
        assertEquals(1,db.count("SELECT COUNT(*) FROM checkout_request"));assertEquals(1,db.count("SELECT COUNT(*) FROM `order`"));
    }
}
