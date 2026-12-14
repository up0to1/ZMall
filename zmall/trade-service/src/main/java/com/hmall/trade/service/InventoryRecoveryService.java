package com.hmall.trade.service;

import com.hmall.api.client.ItemClient;
import com.hmall.api.dto.InventoryCommandDTO;
import com.hmall.api.dto.InventoryCommandResultDTO;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import io.seata.core.context.RootContext;
import com.hmall.common.connector.GlobalCommitVerifier;
import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import org.springframework.beans.factory.annotation.Autowired;
import java.util.*;

/** Durable compensation. Remote calls happen outside the order/database transaction. */
@Service
public class InventoryRecoveryService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ItemClient itemClient;
    private final GlobalCommitVerifier verifier;
    @Autowired(required = false)
    private SalesFactLedger salesFacts;
    private final ObjectMapper json = new ObjectMapper();
    public InventoryRecoveryService(JdbcTemplate jdbc, PlatformTransactionManager transactions, ItemClient itemClient) {
        this(jdbc,transactions,itemClient,xid->CommitState.UNKNOWN);
    }
    @Autowired
    public InventoryRecoveryService(JdbcTemplate jdbc, PlatformTransactionManager transactions, ItemClient itemClient, GlobalCommitVerifier verifier) {
        this.jdbc=jdbc; this.tx=new TransactionTemplate(transactions); this.itemClient=itemClient; this.verifier=verifier;
    }
    public void recordDeduction(long orderId, InventoryCommandDTO command) {
        requireOrderTransaction();
        if (orderId <= 0 || command == null || !"DEDUCT".equals(command.getOperationType())
                || !("order:" + orderId).equals(command.getOperationKey()) || command.getLines() == null || command.getLines().isEmpty()) {
            throw new IllegalArgumentException("无效订单扣减快照");
        }
        jdbc.update("INSERT INTO sku_order_inventory (order_id,deduct_payload,global_xid) VALUES (?,?,?)",
                orderId, encode(command), RootContext.getXID());
    }
    public String enqueue(long orderId, String reason) {
        requireOrderTransaction();
        // Approval is not receipt. Shipped goods must use a separately verified receipt workflow.
        if (orderId <= 0 || !Arrays.asList("UNPAID_CANCEL", "UNSHIPPED_REFUND").contains(reason)) {
            throw new IllegalArgumentException("缺少允许恢复库存的业务事实");
        }
        String key = "restore:order:" + orderId;
        List<String> snapshots = jdbc.query("SELECT deduct_payload FROM sku_order_inventory WHERE order_id=?",
                (row, index) -> row.getString(1), orderId);
        String payload = null;
        if (!snapshots.isEmpty()) {
            InventoryCommandDTO command = decode(snapshots.get(0));
            command.setOriginalOperationKey(command.getOperationKey()); command.setOperationKey(key);
            command.setOperationType("RESTORE"); command.setExpectedRevisions(null); command.setMerchantId(null);
            payload = encode(command);
        }
        jdbc.update("INSERT INTO inventory_recovery_task (order_id,reason,operation_key,payload,status,last_error_code,global_xid) "
                        + "VALUES (?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE id=id", orderId, reason, key, payload,
                payload == null ? "BLOCKED" : "PENDING", payload == null ? "UNMAPPED_LEGACY_ORDER" : null, RootContext.getXID());
        if (salesFacts != null) salesFacts.reverseOrder(orderId, reason, "recovery:" + orderId + ":" + reason);
        return key;
    }
    public int retryPending(int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("重试批次必须为 1–100");
        if (TransactionSynchronizationManager.isActualTransactionActive() || RootContext.getXID() != null) {
            throw new IllegalStateException("重试工作器不能处于订单或全局事务内");
        }
        verifyPendingGlobals(limit);
        int succeeded = 0;
        for (int i = 0; i < limit; i++) {
            Map<String, Object> row = tx.execute(status -> claim());
            if (row == null) break;
            String lease = (String) row.get("lease_token");
            try {
                InventoryCommandResultDTO result = itemClient.executeInventory(decode(String.valueOf(row.get("payload"))));
                if (result == null || !"SUCCEEDED".equals(result.getStatus()) || result.getOperationId() == null) {
                    throw new IllegalStateException("库存服务未返回确认结果");
                }
                int updated = jdbc.update("UPDATE inventory_recovery_task SET status='SUCCEEDED',lease_token=NULL,lease_until=NULL,"
                        + "last_error_code=NULL WHERE id=? AND status='IN_FLIGHT' AND lease_token=?", row.get("id"), lease);
                succeeded += updated;
            } catch (RuntimeException error) {
                // Never persist upstream error text/credentials. Unknown outcomes replay the same key.
                int attempts = ((Number) row.get("attempts")).intValue();
                int seconds = Math.min(3600, 5 * (1 << Math.min(attempts, 9)));
                jdbc.update("UPDATE inventory_recovery_task SET status='PENDING',lease_token=NULL,lease_until=NULL,"
                                + "last_error_code='REMOTE_UNCONFIRMED',next_attempt_at=DATE_ADD(NOW(6),INTERVAL ? SECOND) "
                                + "WHERE id=? AND status='IN_FLIGHT' AND lease_token=?", seconds, row.get("id"), lease);
            }
        }
        return succeeded;
    }
    public String enqueueReturnReceipt(String receiptId) {
        requireOrderTransaction();
        Map<String,Object> receipt=jdbc.queryForMap("SELECT order_id,global_xid FROM inventory_return_receipt WHERE receipt_id=?",receiptId);
        long orderId=((Number)receipt.get("order_id")).longValue();
        String snapshot=jdbc.queryForObject("SELECT deduct_payload FROM sku_order_inventory WHERE order_id=?",String.class,orderId);
        InventoryCommandDTO original=decode(snapshot);
        InventoryCommandDTO restore=new InventoryCommandDTO(); restore.setOperationType("RESTORE");
        String key="restore:return:"+receiptId;
        restore.setOperationKey(key); restore.setOriginalOperationKey(original.getOperationKey());
        List<com.hmall.api.dto.InventoryCommandLineDTO> lines=jdbc.query("SELECT order_line_ref,item_id,sku_id,quantity "
                + "FROM inventory_return_receipt_line WHERE receipt_id=? ORDER BY order_line_ref",(row,index)->{
            var line=new com.hmall.api.dto.InventoryCommandLineDTO(); line.setOrderLineRef(row.getString(1));
            line.setItemId(row.getLong(2)); line.setSkuId(row.getLong(3)); line.setNum(row.getInt(4)); return line;
        },receiptId);
        if (lines.isEmpty()) throw new IllegalArgumentException("缺少实物收货明细");
        restore.setLines(lines);
        jdbc.update("INSERT INTO inventory_recovery_task (order_id,reason,operation_key,payload,status,global_xid) "
                + "VALUES (?,?,?,?,'PENDING',?) ON DUPLICATE KEY UPDATE id=id",orderId,"RETURN_RECEIVED:"+receiptId,key,
                encode(restore),receipt.get("global_xid"));
        if (salesFacts != null) salesFacts.recordReturnReceipt(receiptId);
        return key;
    }
    private Map<String, Object> claim() {
        // XIDs remain intact. Only positive persisted TC decisions make global work eligible.
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT t.id,t.payload,t.attempts FROM inventory_recovery_task t "
                + "JOIN sku_order_inventory s ON s.order_id=t.order_id "
                + "LEFT JOIN inventory_global_decision d ON d.xid=s.global_xid "
                + "LEFT JOIN inventory_global_decision g ON g.xid=t.global_xid "
                + "WHERE (s.global_xid IS NULL OR d.terminal_state='COMMITTED') AND (t.global_xid IS NULL OR g.terminal_state='COMMITTED') "
                + "AND ((t.status='PENDING' AND t.next_attempt_at<=NOW(6)) OR (t.status='IN_FLIGHT' AND t.lease_until<=NOW(6))) "
                + "ORDER BY t.id LIMIT 1 FOR UPDATE SKIP LOCKED");
        if (rows.isEmpty()) return null;
        Map<String, Object> row = rows.get(0);
        String lease = UUID.randomUUID().toString();
        jdbc.update("UPDATE inventory_recovery_task SET status='IN_FLIGHT',lease_token=?,"
                + "lease_until=DATE_ADD(NOW(6),INTERVAL 120 SECOND),attempts=attempts+1 WHERE id=?", lease, row.get("id"));
        row.put("lease_token", lease); row.put("attempts", ((Number) row.get("attempts")).intValue() + 1);
        return row;
    }
    private void verifyPendingGlobals(int limit) {
        blockRolledBack();
        List<Map<String,Object>> rows=jdbc.queryForList("SELECT t.id,s.global_xid AS deduction_xid,t.global_xid AS recovery_xid "
                + "FROM inventory_recovery_task t JOIN sku_order_inventory s ON s.order_id=t.order_id "
                + "LEFT JOIN inventory_global_decision d ON d.xid=s.global_xid LEFT JOIN inventory_global_decision g ON g.xid=t.global_xid "
                + "WHERE ((t.status='PENDING' AND t.next_attempt_at<=NOW(6)) OR (t.status='IN_FLIGHT' AND t.lease_until<=NOW(6))) "
                + "AND ((s.global_xid IS NOT NULL AND d.xid IS NULL) OR (t.global_xid IS NOT NULL AND g.xid IS NULL)) "
                + "ORDER BY t.updated_at,t.id LIMIT ?",limit);
        Map<String,CommitState> checked=new HashMap<>();
        for(Map<String,Object> row:rows) {
            String deduction=(String)row.get("deduction_xid"), recovery=(String)row.get("recovery_xid");
            CommitState source=deduction==null?CommitState.COMMITTED:checked.computeIfAbsent(deduction,this::resolveGlobal);
            CommitState outcome=recovery==null?CommitState.COMMITTED:checked.computeIfAbsent(recovery,this::resolveGlobal);
            String code=source==CommitState.COMMITTED && outcome==CommitState.COMMITTED ? null : "GLOBAL_COMMIT_UNVERIFIED";
            // Rotate unresolved rows so one long-running global transaction cannot starve later work.
            jdbc.update("UPDATE inventory_recovery_task SET last_error_code=?,updated_at=NOW(6) WHERE id=? AND status='PENDING'",code,row.get("id"));
        }
        blockRolledBack();
    }
    private void blockRolledBack() {
        jdbc.update("UPDATE inventory_recovery_task t JOIN sku_order_inventory s ON s.order_id=t.order_id "
                + "LEFT JOIN inventory_global_decision d ON d.xid=s.global_xid LEFT JOIN inventory_global_decision g ON g.xid=t.global_xid "
                + "SET t.status='BLOCKED',t.last_error_code='GLOBAL_ROLLED_BACK',t.lease_token=NULL,t.lease_until=NULL "
                + "WHERE (t.status='PENDING' OR (t.status='IN_FLIGHT' AND t.lease_until<=NOW(6))) "
                + "AND (d.terminal_state='ROLLED_BACK' OR g.terminal_state='ROLLED_BACK')");
    }
    private CommitState resolveGlobal(String xid) {
        if(xid==null) return CommitState.COMMITTED;
        List<String> proof=jdbc.query("SELECT terminal_state FROM inventory_global_decision WHERE xid=?",(row,index)->row.getString(1),xid);
        if(!proof.isEmpty()) return CommitState.valueOf(proof.get(0));
        CommitState state;
        try { state=verifier.status(xid); }
        catch(RuntimeException error) { state=CommitState.UNKNOWN; }
        if(state==CommitState.COMMITTED || state==CommitState.ROLLED_BACK) {
            jdbc.update("INSERT INTO inventory_global_decision (xid,terminal_state) VALUES (?,?) ON DUPLICATE KEY UPDATE xid=xid",xid,state.name());
            return CommitState.valueOf(jdbc.queryForObject("SELECT terminal_state FROM inventory_global_decision WHERE xid=?",String.class,xid));
        }
        return state==null ? CommitState.UNKNOWN : state;
    }
    public boolean globalCommitted(String xid) { return resolveGlobal(xid)==CommitState.COMMITTED; }
    CommitState globalOutcome(String xid) { return resolveGlobal(xid); }
    private static void requireOrderTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("库存恢复任务必须与订单状态同事务保存");
        }
    }
    private String encode(InventoryCommandDTO command) {
        try { return json.writeValueAsString(command); }
        catch (JsonProcessingException error) { throw new IllegalStateException("库存快照序列化失败", error); }
    }
    private InventoryCommandDTO decode(String payload) {
        try { return json.readValue(payload, InventoryCommandDTO.class); }
        catch (JsonProcessingException error) { throw new IllegalStateException("库存快照损坏", error); }
    }
}
