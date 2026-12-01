package com.hmall.trade.service;

import com.hmall.api.client.ItemClient;
import com.hmall.api.dto.*;
import org.junit.jupiter.api.*;
import java.util.*;
import io.seata.core.context.RootContext;
import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class SkuOrderRecoveryTest {
    private TradeInventoryFixture fixture;
    private InventoryRecoveryService service;
    private ItemClient remote;
    private final List<String> successfulRequests = new ArrayList<>();
    @BeforeEach void setup() throws Exception {
        fixture = new TradeInventoryFixture(); fixture.migrate();
        remote = mock(ItemClient.class);
        service = new InventoryRecoveryService(fixture.jdbc, fixture.manager, remote);
    }
    @AfterEach void cleanup() throws Exception { if (fixture != null) fixture.close(); }
    private InventoryCommandDTO deduction() {
        var line = new InventoryCommandLineDTO(); line.setItemId(1L); line.setSkuId(101L);
        line.setOrderLineRef("900:101"); line.setNum(2);
        var command = new InventoryCommandDTO(); command.setOperationKey("order:900"); command.setOperationType("DEDUCT");
        command.setLines(Collections.singletonList(line)); return command;
    }
    private void seed() {
        fixture.tx.executeWithoutResult(tx -> service.recordDeduction(900, deduction()));
    }
    private void acceptRequests() {
        doAnswer(invocation -> {
            InventoryCommandDTO command = invocation.getArgument(0);
            // A dependency boundary fake checks the real restore payload, not just the method name.
            assertEquals("RESTORE", command.getOperationType()); assertEquals("order:900", command.getOriginalOperationKey());
            assertEquals(101L, command.getLines().get(0).getSkuId()); assertEquals(2, command.getLines().get(0).getNum());
            assertEquals("900:101", command.getLines().get(0).getOrderLineRef());
            successfulRequests.add(command.getOperationKey());
            var result = new InventoryCommandResultDTO(); result.setOperationId(12L); result.setStatus("SUCCEEDED"); return result;
        }).when(remote).executeInventory(any());
    }
    @Test void orderStateAndRecoveryTaskCommitOrRollBackTogether() {
        seed();
        assertThrows(IllegalStateException.class, () -> fixture.tx.executeWithoutResult(tx -> {
            fixture.jdbc.update("UPDATE test_order SET status=5 WHERE id=900");
            service.enqueue(900, "UNPAID_CANCEL"); throw new IllegalStateException("injected rollback");
        }));
        assertEquals(1, fixture.count("SELECT status FROM test_order WHERE id=900"));
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM inventory_recovery_task"));
        fixture.tx.executeWithoutResult(tx -> {
            fixture.jdbc.update("UPDATE test_order SET status=5 WHERE id=900"); service.enqueue(900, "UNPAID_CANCEL");
        });
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM inventory_recovery_task WHERE status='PENDING'"));
    }
    @Test void duplicateCancellationSurvivesServiceRestartAndRestoresOnce() {
        seed(); acceptRequests();
        fixture.tx.executeWithoutResult(tx -> { service.enqueue(900, "UNPAID_CANCEL"); service.enqueue(900, "UNPAID_CANCEL"); });
        service = new InventoryRecoveryService(fixture.jdbc, fixture.manager, remote);
        assertEquals(1, service.retryPending(10)); assertEquals(0, service.retryPending(10));
        assertEquals(List.of("restore:order:900"), successfulRequests);
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM inventory_recovery_task WHERE status='SUCCEEDED'"));
    }
    @Test void lostResponseKeepsPendingAndReplaysSameOperationKey() {
        seed();
        List<String> attempted = new ArrayList<>();
        when(remote.executeInventory(any())).thenAnswer(invocation -> {
            attempted.add(((InventoryCommandDTO) invocation.getArgument(0)).getOperationKey());
            throw new IllegalStateException("response lost after source commit");
        });
        fixture.tx.executeWithoutResult(tx -> service.enqueue(900, "UNPAID_CANCEL"));
        assertEquals(0, service.retryPending(10));
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM inventory_recovery_task WHERE status='PENDING' AND attempts=1"));
        fixture.jdbc.update("UPDATE inventory_recovery_task SET next_attempt_at=CURRENT_TIMESTAMP(6)");
        acceptRequests(); service = new InventoryRecoveryService(fixture.jdbc, fixture.manager, remote);
        assertEquals(1, service.retryPending(10));
        assertEquals(List.of("restore:order:900"), attempted);
        assertEquals(attempted, successfulRequests);
    }
    @Test void expiredLeaseCanBeRecoveredButLiveLeaseCannotBeStolen() {
        seed(); acceptRequests(); fixture.tx.executeWithoutResult(tx -> service.enqueue(900, "UNPAID_CANCEL"));
        fixture.jdbc.update("UPDATE inventory_recovery_task SET status='IN_FLIGHT',lease_token='crashed',lease_until=DATE_ADD(NOW(6),INTERVAL 1 MINUTE)");
        assertEquals(0, service.retryPending(10));
        fixture.jdbc.update("UPDATE inventory_recovery_task SET lease_until=DATE_SUB(NOW(6),INTERVAL 1 MINUTE)");
        assertEquals(1, service.retryPending(10));
    }
    @Test void unknownHistoricalSkuIsBlockedNotAssignedDefault() {
        fixture.tx.executeWithoutResult(tx -> service.enqueue(900, "UNPAID_CANCEL"));
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM inventory_recovery_task WHERE status='BLOCKED' AND last_error_code='UNMAPPED_LEGACY_ORDER'"));
        assertEquals(0, service.retryPending(10));
    }
    @Test void enqueueRequiresOrderTransactionAndReturnApprovalCannotRestore() {
        assertThrows(IllegalStateException.class, () -> service.enqueue(900, "UNPAID_CANCEL"));
        seed();
        assertThrows(IllegalArgumentException.class,
                () -> fixture.tx.executeWithoutResult(tx -> service.enqueue(900, "RETURN_APPROVED")));
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM inventory_recovery_task"));
    }
    @Test void unverifiedGlobalDeductionCannotBeRestoredByBackgroundWorker() {
        RootContext.bind("test-global-transaction-pending");
        try { seed(); } finally { RootContext.unbind(); }
        acceptRequests(); fixture.tx.executeWithoutResult(tx -> service.enqueue(900, "UNPAID_CANCEL"));
        assertEquals(0, service.retryPending(10));
        assertTrue(successfulRequests.isEmpty());
    }
    private void seedGlobal(String xid) {
        RootContext.bind(xid); try { seed(); } finally { RootContext.unbind(); }
    }
    @Test void positiveGlobalCommitReleasesRecoveryWithoutErasingXid() {
        seedGlobal("test-deduction-xid"); acceptRequests();
        var state=new AtomicReference<>(CommitState.PENDING);
        service=new InventoryRecoveryService(fixture.jdbc,fixture.manager,remote,xid->state.get());
        fixture.tx.executeWithoutResult(tx->service.enqueue(900,"UNPAID_CANCEL"));
        assertEquals(0,service.retryPending(10));
        state.set(CommitState.COMMITTED); assertEquals(1,service.retryPending(10));
        assertEquals(1,fixture.count("SELECT COUNT(*) FROM inventory_global_decision WHERE terminal_state='COMMITTED'"));
        assertEquals(1,fixture.count("SELECT COUNT(*) FROM sku_order_inventory WHERE global_xid='test-deduction-xid'"));
    }
    @Test void globallyRolledBackDeductionIsBlockedNotRestored() {
        seedGlobal("test-rolled-back-xid"); acceptRequests();
        service=new InventoryRecoveryService(fixture.jdbc,fixture.manager,remote,xid->CommitState.ROLLED_BACK);
        fixture.tx.executeWithoutResult(tx->service.enqueue(900,"UNPAID_CANCEL"));
        assertEquals(0,service.retryPending(10));
        assertEquals(1,fixture.count("SELECT COUNT(*) FROM inventory_recovery_task WHERE status='BLOCKED' AND last_error_code='GLOBAL_ROLLED_BACK'"));
        assertTrue(successfulRequests.isEmpty());
    }
    @Test void recoveryGlobalTransactionMustAlsoCommitBeforeDispatch() {
        seedGlobal("test-source-xid"); acceptRequests();
        var cancelState=new AtomicReference<>(CommitState.PENDING);
        service=new InventoryRecoveryService(fixture.jdbc,fixture.manager,remote,
                xid->xid.equals("test-source-xid")?CommitState.COMMITTED:cancelState.get());
        RootContext.bind("test-cancel-xid");
        try { fixture.tx.executeWithoutResult(tx->service.enqueue(900,"UNPAID_CANCEL")); } finally { RootContext.unbind(); }
        assertEquals(0,service.retryPending(10));
        cancelState.set(CommitState.COMMITTED); assertEquals(1,service.retryPending(10));
        assertEquals(2,fixture.count("SELECT COUNT(*) FROM inventory_global_decision WHERE terminal_state='COMMITTED'"));
    }
    @Test void terminalProofSurvivesRestartAndLaterRetiredTcState() {
        seedGlobal("test-source-xid"); acceptRequests();
        service=new InventoryRecoveryService(fixture.jdbc,fixture.manager,remote,xid->CommitState.COMMITTED);
        fixture.tx.executeWithoutResult(tx->service.enqueue(900,"UNPAID_CANCEL")); assertEquals(1,service.retryPending(10));
        service=new InventoryRecoveryService(fixture.jdbc,fixture.manager,remote,xid->CommitState.UNKNOWN);
        fixture.tx.executeWithoutResult(tx->service.enqueue(900,"UNSHIPPED_REFUND")); assertEquals(1,service.retryPending(10));
        assertEquals(List.of("restore:order:900","restore:order:900"),successfulRequests);
    }
    @Test void longPendingTransactionDoesNotStarveLaterCommittedRecovery() {
        seedGlobal("test-old-pending-xid");
        var later=deduction(); later.setOperationKey("order:901"); later.getLines().get(0).setOrderLineRef("901:101");
        RootContext.bind("test-later-committed-xid");
        try { fixture.tx.executeWithoutResult(tx->service.recordDeduction(901,later)); } finally { RootContext.unbind(); }
        service=new InventoryRecoveryService(fixture.jdbc,fixture.manager,remote,
                xid->xid.equals("test-old-pending-xid")?CommitState.PENDING:CommitState.COMMITTED);
        fixture.tx.executeWithoutResult(tx->{service.enqueue(900,"UNPAID_CANCEL");service.enqueue(901,"UNPAID_CANCEL");});
        when(remote.executeInventory(any())).thenAnswer(invocation->{
            InventoryCommandDTO command=invocation.getArgument(0);
            assertEquals("order:901",command.getOriginalOperationKey());
            var result=new InventoryCommandResultDTO();result.setOperationId(20L);result.setStatus("SUCCEEDED");return result;
        });
        assertEquals(0,service.retryPending(1));
        assertEquals(1,service.retryPending(1));
        assertEquals(1,fixture.count("SELECT COUNT(*) FROM inventory_recovery_task WHERE order_id=900 AND status='PENDING'"));
    }
}
