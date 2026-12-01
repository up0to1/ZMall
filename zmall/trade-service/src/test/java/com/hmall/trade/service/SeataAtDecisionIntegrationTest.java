package com.hmall.trade.service;

import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import io.seata.core.context.RootContext;
import io.seata.core.model.GlobalStatus;
import io.seata.core.rpc.netty.AbstractNettyRemotingClient;
import io.seata.core.rpc.netty.RmNettyRemotingClient;
import io.seata.core.rpc.netty.TmNettyRemotingClient;
import io.seata.rm.datasource.DataSourceProxy;
import io.seata.tm.TransactionManagerHolder;
import io.seata.tm.api.GlobalTransaction;
import io.seata.tm.api.GlobalTransactionContext;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import com.hmall.api.client.ItemClient;
import com.hmall.api.dto.*;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;
import static org.junit.jupiter.api.Assertions.*;

/** Real Seata 1.5.2 TM/RM and MySQL AT, not a mock of transaction states. */
@EnabledIfEnvironmentVariable(named="ZMALL_TEST_SEATA",matches="true")
class SeataAtDecisionIntegrationTest {
    private static JdbcTemplate tc;
    private static final List<TradeInventoryFixture> retiredSchemas = new ArrayList<>();
    @BeforeAll static void connectIsolatedCoordinator() throws Exception {
        tc=SeataAtTestSupport.initialize(true);
    }
    @AfterAll static void disconnect() throws Exception {
        RootContext.unbind();
        stopAndAwait(RmNettyRemotingClient.getInstance());
        stopAndAwait(TmNettyRemotingClient.getInstance());
        boolean settled = tc != null
                && tc.queryForObject("SELECT COUNT(*) FROM global_table WHERE application_id='mallwork-at-test'", Integer.class) == 0;
        for (TradeInventoryFixture schema : retiredSchemas) {
            try {
                Integer undoTable = schema.jdbc.queryForObject(
                        "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='undo_log'",
                        Integer.class);
                if (undoTable != null && undoTable > 0 && schema.count("SELECT COUNT(*) FROM undo_log") != 0) settled = false;
            } catch (RuntimeException failure) {
                settled = false;
            }
        }
        if (!settled) {
            System.err.println("Seata AT test not settled; retaining disposable schemas for inspection: "
                    + retiredSchemas.stream().map(TradeInventoryFixture::diagnosticSchema).collect(Collectors.toList()));
            return;
        }
        for (TradeInventoryFixture schema : retiredSchemas) schema.close();
        retiredSchemas.clear();
    }
    private static void stopAndAwait(AbstractNettyRemotingClient client) throws Exception {
        ExecutorService messages = (ExecutorService) ReflectionTestUtils.getField(client, "messageExecutor");
        Object bootstrap = ReflectionTestUtils.getField(client, "clientBootstrap");
        assertNotNull(bootstrap);
        var worker = (io.netty.channel.EventLoopGroup) ReflectionTestUtils.getField(bootstrap, "eventLoopGroupWorker");
        var handlers = (io.netty.util.concurrent.EventExecutorGroup) ReflectionTestUtils.getField(bootstrap, "defaultEventExecutorGroup");
        client.destroy();
        assertNotNull(worker);
        assertNotNull(messages);
        assertTrue(worker.terminationFuture().await(15, TimeUnit.SECONDS), "Retaining test schemas: Netty worker still active");
        if (handlers != null) assertTrue(handlers.terminationFuture().await(15, TimeUnit.SECONDS), "Retaining test schemas: Netty handlers still active");
        assertTrue(messages.awaitTermination(15, TimeUnit.SECONDS), "Retaining test schemas: database message handlers still active");
    }
    private JdbcTemplate branch(TradeInventoryFixture db) {
        db.jdbc.execute("CREATE TABLE undo_log (branch_id BIGINT NOT NULL,xid VARCHAR(128) NOT NULL,context VARCHAR(128) NOT NULL,rollback_info LONGBLOB NOT NULL,log_status INT NOT NULL,log_created DATETIME(6) NOT NULL,log_modified DATETIME(6) NOT NULL,UNIQUE KEY ux_undo_log(xid,branch_id)) ENGINE=InnoDB");
        db.jdbc.execute("CREATE TABLE at_stock_probe (id BIGINT PRIMARY KEY, stock INT NOT NULL) ENGINE=InnoDB");
        db.jdbc.update("INSERT INTO at_stock_probe VALUES (101,5)");
        return new JdbcTemplate(new DataSourceProxy(db.jdbc.getDataSource()));
    }
    private void awaitCleanup(String xid) {
        assertTimeoutPreemptively(Duration.ofSeconds(60),()->{
            while(tc.queryForObject("SELECT COUNT(*) FROM global_table WHERE xid=?",Integer.class,xid)!=0) Thread.sleep(100);
        });
    }
    private void awaitUndoCleanup(TradeInventoryFixture... databases) {
        assertTimeoutPreemptively(Duration.ofSeconds(20),()->{
            for(var db:databases) while(db.count("SELECT COUNT(*) FROM undo_log")!=0) Thread.sleep(100);
        });
    }
    @Test void twoCommittedAtBranchesRetainProofAfterCoordinatorCleanup() throws Exception {
            TradeInventoryFixture stock=new TradeInventoryFixture(); retiredSchemas.add(stock);
            TradeInventoryFixture order=new TradeInventoryFixture(); retiredSchemas.add(order);
            JdbcTemplate stockAt=branch(stock),orderAt=branch(order);
            GlobalTransaction global=GlobalTransactionContext.createNew(); global.begin(30000,"inventory-commit-probe");
            String xid=global.getXid();
            try {
                stockAt.update("UPDATE at_stock_probe SET stock=stock-2 WHERE id=101");
                orderAt.update("UPDATE test_order SET status=2 WHERE id=900");
                assertEquals(2,tc.queryForObject("SELECT COUNT(*) FROM branch_table WHERE xid=?",Integer.class,xid));
                global.commit();
                awaitCleanup(xid);
                assertEquals(GlobalStatus.Finished,TransactionManagerHolder.get().getStatus(xid));
                assertEquals(3,stock.jdbc.queryForObject("SELECT stock FROM at_stock_probe WHERE id=101",Integer.class));
                assertEquals(2,order.jdbc.queryForObject("SELECT status FROM test_order WHERE id=900",Integer.class));
                var restarted=new SeataGlobalCommitVerifier(TransactionManagerHolder.get(),new SeataDecisionJournal(tc.getDataSource()));
                assertEquals(CommitState.COMMITTED,restarted.status(xid));
                assertEquals(CommitState.UNKNOWN,restarted.status("127.0.0.1:18091:unknown"));
                awaitUndoCleanup(stock,order);
            } finally { if(RootContext.getXID()!=null) global.rollback(); }
    }
    @Test void rollbackAfterDeductionRestoresBothBranchesAndNeverYieldsCommitProof() throws Exception {
            TradeInventoryFixture stock=new TradeInventoryFixture(); retiredSchemas.add(stock);
            TradeInventoryFixture order=new TradeInventoryFixture(); retiredSchemas.add(order);
            JdbcTemplate stockAt=branch(stock),orderAt=branch(order);
            GlobalTransaction global=GlobalTransactionContext.createNew(); global.begin(30000,"inventory-rollback-probe");
            String xid=global.getXid();
            try {
                stockAt.update("UPDATE at_stock_probe SET stock=stock-2 WHERE id=101");
                orderAt.update("UPDATE test_order SET status=2 WHERE id=900");
                assertEquals(3,stock.jdbc.queryForObject("SELECT stock FROM at_stock_probe WHERE id=101",Integer.class));
                global.rollback(); awaitCleanup(xid);
                assertEquals(5,stock.jdbc.queryForObject("SELECT stock FROM at_stock_probe WHERE id=101",Integer.class));
                assertEquals(1,order.jdbc.queryForObject("SELECT status FROM test_order WHERE id=900",Integer.class));
                assertNotEquals(CommitState.COMMITTED,new SeataDecisionJournal(tc.getDataSource()).status(xid));
                assertEquals(CommitState.ROLLED_BACK,new SeataDecisionJournal(tc.getDataSource()).status(xid));
                awaitUndoCleanup(stock,order);
            } finally { if(RootContext.getXID()!=null) global.rollback(); }
    }
    @Test void originalRecoveryWorkerCanRestoreWhenClientDiscardedCommitResultAndTcCleanedSession() throws Exception {
            TradeInventoryFixture stock=new TradeInventoryFixture(); retiredSchemas.add(stock);
            TradeInventoryFixture order=new TradeInventoryFixture(); retiredSchemas.add(order);
            order.migrate(); JdbcTemplate stockAt=branch(stock),orderAt=branch(order);
            var transactions=new DataSourceTransactionManager(orderAt.getDataSource());
            var verifier=new SeataGlobalCommitVerifier(TransactionManagerHolder.get(),new SeataDecisionJournal(tc.getDataSource()));
            ItemClient source=mock(ItemClient.class); // Transport boundary only; worker/transactions/TC are real.
            when(source.executeInventory(any())).thenAnswer(call->{
                InventoryCommandDTO restore=call.getArgument(0);
                assertEquals("restore:order:900",restore.getOperationKey()); assertEquals("order:900",restore.getOriginalOperationKey());
                assertEquals("RESTORE",restore.getOperationType()); assertEquals(101L,restore.getLines().get(0).getSkuId());
                assertEquals(2,restore.getLines().get(0).getNum());
                stock.jdbc.update("UPDATE at_stock_probe SET stock=stock+2 WHERE id=101");
                var confirmed=new InventoryCommandResultDTO(); confirmed.setOperationId(1L); confirmed.setStatus("SUCCEEDED"); return confirmed;
            });
            var worker=new InventoryRecoveryService(orderAt,transactions,source,verifier);
            var line=new InventoryCommandLineDTO(); line.setItemId(1L); line.setSkuId(101L); line.setNum(2); line.setOrderLineRef("900:101");
            var deduction=new InventoryCommandDTO(); deduction.setOperationKey("order:900"); deduction.setOperationType("DEDUCT");
            deduction.setLines(java.util.List.of(line));
            GlobalTransaction global=GlobalTransactionContext.createNew(); global.begin(30000,"inventory-recovery-probe"); String xid=global.getXid();
            try {
                stockAt.update("UPDATE at_stock_probe SET stock=stock-2 WHERE id=101");
                new TransactionTemplate(transactions).executeWithoutResult(tx->worker.recordDeduction(900,deduction));
                // TC really commits; deliberately discard the client result instead of recording a local proof.
                TransactionManagerHolder.get().commit(xid); RootContext.unbind();
                awaitCleanup(xid); awaitUndoCleanup(stock,order);
                assertEquals(GlobalStatus.Finished,TransactionManagerHolder.get().getStatus(xid));
                assertEquals(xid,order.jdbc.queryForObject("SELECT global_xid FROM sku_order_inventory WHERE order_id=900",String.class));
                order.tx.executeWithoutResult(tx->new InventoryRecoveryService(order.jdbc,order.manager,source,verifier).enqueue(900,"UNPAID_CANCEL"));
                var restarted=new InventoryRecoveryService(order.jdbc,order.manager,source,verifier);
                assertEquals(1,restarted.retryPending(10)); assertEquals(0,restarted.retryPending(10));
                assertEquals(5,stock.jdbc.queryForObject("SELECT stock FROM at_stock_probe WHERE id=101",Integer.class));
                assertEquals(1,order.count("SELECT COUNT(*) FROM inventory_global_decision WHERE terminal_state='COMMITTED'"));
            } finally { if(RootContext.getXID()!=null) global.rollback(); }
    }
}
