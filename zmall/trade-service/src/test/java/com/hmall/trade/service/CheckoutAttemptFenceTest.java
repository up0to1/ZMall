package com.hmall.trade.service;

import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import io.seata.core.context.RootContext;
import org.junit.jupiter.api.*;
import java.util.Map;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real independent MySQL commits; the global status reader is the only boundary double. */
class CheckoutAttemptFenceTest {
    private TradeInventoryFixture db;
    private CheckoutAttemptFence fence;
    private final Map<String,CommitState> decisions=new ConcurrentHashMap<>();
    private static final String KEY="checkout-fence-test-01", HASH="a".repeat(64);
    @BeforeEach void setup() throws Exception {
        db=new TradeInventoryFixture();db.migrate("005_checkout_requests.sql");
        fence=new CheckoutAttemptFence(db.jdbc,db.manager,xid->decisions.getOrDefault(xid,CommitState.UNKNOWN));
    }
    @AfterEach void cleanup() throws Exception {RootContext.unbind();if(db!=null)db.close();}
    private void reserve(String xid) {
        RootContext.bind(xid);
        try {db.tx.execute(status->{fence.reserve(20,KEY,HASH);assertEquals(xid,RootContext.getXID());return null;});}
        finally {RootContext.unbind();}
    }
    @Test void outerRollbackPreservesAttemptAndRestoresOriginalContext() {
        RootContext.bind("original");
        assertThrows(IllegalStateException.class,()->db.tx.execute(status->{
            fence.reserve(20,KEY,HASH);
            db.jdbc.update("UPDATE test_order SET status=5 WHERE id=900");
            assertEquals("original",RootContext.getXID());throw new IllegalStateException("business rollback");
        }));
        assertEquals("original",RootContext.getXID());
        assertEquals("original",db.jdbc.queryForObject("SELECT attempt_xid FROM checkout_attempt_fence",String.class));
        assertEquals(1,db.count("SELECT status FROM test_order WHERE id=900"));
    }
    @Test void unknownPendingAndCommittedWithoutMappingAllBlockNewAttempt() {
        reserve("original");
        for(CommitState state:new CommitState[]{CommitState.UNKNOWN,CommitState.PENDING,CommitState.COMMITTED}) {
            decisions.put("original",state);
            assertEquals(503,assertThrows(CheckoutException.class,()->fence.checkRetry(20,KEY,HASH)).getCode());
            assertEquals(503,assertThrows(CheckoutException.class,()->reserve("next")).getCode());
            assertEquals("original",db.jdbc.queryForObject("SELECT attempt_xid FROM checkout_attempt_fence",String.class));
        }
    }
    @Test void confirmedRollbackAndRemovedMappingAllowReplacementAcrossServiceRestart() {
        reserve("original");decisions.put("original",CommitState.ROLLED_BACK);
        fence=new CheckoutAttemptFence(db.jdbc,db.manager,xid->decisions.getOrDefault(xid,CommitState.UNKNOWN));
        assertDoesNotThrow(()->fence.checkRetry(20,KEY,HASH));reserve("next");
        assertEquals("next",db.jdbc.queryForObject("SELECT attempt_xid FROM checkout_attempt_fence",String.class));
        assertEquals(1,db.count("SELECT COUNT(*) FROM checkout_attempt_fence"));
    }
    @Test void rollbackProofDoesNotOverrideAnUnremovedBusinessMapping() {
        reserve("original");decisions.put("original",CommitState.ROLLED_BACK);
        db.jdbc.update("INSERT INTO checkout_request(id,user_id,request_key,payload_hash,global_xid) VALUES(1,20,?,?,?)",KEY,HASH,"original");
        assertThrows(CheckoutException.class,()->fence.checkRetry(20,KEY,HASH));
        assertThrows(CheckoutException.class,()->reserve("next"));
        assertEquals("original",db.jdbc.queryForObject("SELECT attempt_xid FROM checkout_attempt_fence",String.class));
    }
    @Test void sameKeyChangedHashConflictsEvenAfterRollback() {
        reserve("original");decisions.put("original",CommitState.ROLLED_BACK);RootContext.bind("next");
        assertEquals(409,assertThrows(CheckoutException.class,()->fence.checkRetry(20,KEY,"b".repeat(64))).getCode());
        assertEquals(409,assertThrows(CheckoutException.class,()->db.tx.execute(status->{fence.reserve(20,KEY,"b".repeat(64));return null;})).getCode());
        assertEquals("next",RootContext.getXID());assertEquals(HASH,db.jdbc.queryForObject("SELECT payload_hash FROM checkout_attempt_fence",String.class));
    }
    @Test void racingReplacementsOnlyOneOwnsTheNextAttempt() throws Exception {
        reserve("original");decisions.put("original",CommitState.ROLLED_BACK);
        var start=new CountDownLatch(1);var threads=Executors.newFixedThreadPool(2);
        try {
            Callable<Boolean> one=()->{start.await();try{reserve(Thread.currentThread().getName());return true;}catch(CheckoutException blocked){assertEquals(503,blocked.getCode());return false;}};
            var first=threads.submit(one);var second=threads.submit(one);start.countDown();
            assertNotEquals(first.get(10,TimeUnit.SECONDS),second.get(10,TimeUnit.SECONDS));
            assertEquals(1,db.count("SELECT COUNT(*) FROM checkout_attempt_fence"));
        } finally {threads.shutdownNow();}
    }
    @Test void fenceIsIsolatedByUserAndRequiresGlobalAndLocalTransaction() {
        reserve("original");assertDoesNotThrow(()->fence.checkRetry(21,KEY,HASH));
        RootContext.bind("other");db.tx.execute(status->{fence.reserve(21,KEY,HASH);return null;});
        assertEquals(2,db.count("SELECT COUNT(*) FROM checkout_attempt_fence"));
        assertThrows(IllegalStateException.class,()->fence.reserve(20,KEY,HASH));
        RootContext.unbind();assertThrows(IllegalStateException.class,()->db.tx.execute(status->{fence.reserve(20,KEY,HASH);return null;}));
    }
    @Test void fenceSqlFailureRestoresXidAndNeverChangesBusinessData() {
        db.jdbc.execute("RENAME TABLE checkout_attempt_fence TO saved_attempt_fence"); // Only this disposable schema.
        RootContext.bind("original");
        assertThrows(RuntimeException.class,()->db.tx.execute(status->{fence.reserve(20,KEY,HASH);return null;}));
        assertEquals("original",RootContext.getXID());assertEquals(1,db.count("SELECT status FROM test_order WHERE id=900"));
        assertEquals(0,db.count("SELECT COUNT(*) FROM checkout_request"));
    }
}
