package com.hmall.trade.service;

import com.hmall.trade.domain.dto.ReturnReceiptDTO;
import com.hmall.api.dto.InventoryCommandDTO;
import com.hmall.api.dto.InventoryCommandLineDTO;
import com.hmall.api.vo.MerchantOrderVO.ReturnReceiptLineVO;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.seata.core.context.RootContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

/** Records merchant-confirmed physical returns; never converts refund approval into stock. */
@Service
public class InventoryReturnReceiptService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final InventoryRecoveryService recovery;
    private final ObjectMapper json = new ObjectMapper();
    public InventoryReturnReceiptService(JdbcTemplate jdbc, PlatformTransactionManager tx, InventoryRecoveryService recovery) {
        this.jdbc=jdbc; this.tx=new TransactionTemplate(tx); this.recovery=recovery;
    }
    public void authorize(long orderId, Long merchantId) {
        requireActor(merchantId);
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("退货授权必须与审核状态同事务保存");
        lockClosedShipment(orderId);
        List<Map<String,Object>> rows = jdbc.queryForList("SELECT merchant_id FROM order_detail WHERE order_id=?", orderId);
        if (rows.isEmpty() || rows.stream().anyMatch(row -> !merchantId.equals(asLong(row.get("merchant_id"))))) {
            throw new SecurityException("不能批准其他商家的订单行");
        }
        jdbc.update("INSERT INTO inventory_return_authorization (order_id,merchant_id,global_xid) VALUES (?,?,?) "
                + "ON DUPLICATE KEY UPDATE order_id=order_id", orderId,merchantId,RootContext.getXID());
    }
    public ReturnReceiptDTO.Result receive(long orderId, Long merchantId, String key, ReturnReceiptDTO input) {
        requireActor(merchantId);
        if (orderId<=0 || key==null || !key.matches("[A-Za-z0-9:_./-]{1,64}")) throw new IllegalArgumentException("需要有效收货幂等键及订单");
        TreeMap<Long,Integer> quantities = quantities(input);
        String hash=hash(orderId,quantities);
        return tx.execute(status -> receiveLocked(orderId,merchantId,key,quantities,hash));
    }

    public List<ReturnReceiptLineVO> preview(long orderId, Long merchantId) {
        requireActor(merchantId);
        List<Map<String, Object>> authorized = jdbc.queryForList(
                "SELECT a.global_xid,s.deduct_payload FROM inventory_return_authorization a "
                        + "JOIN sku_order_inventory s ON s.order_id=a.order_id WHERE a.order_id=? AND a.merchant_id=?",
                orderId, merchantId);
        if (authorized.isEmpty() || !recovery.globalCommitted((String) authorized.get(0).get("global_xid"))) {
            return Collections.emptyList();
        }
        Map<Long, InventoryCommandLineDTO> original = originalLines((String) authorized.get(0).get("deduct_payload"));
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT d.id,d.item_id,d.sku_id,d.name,d.num,COALESCE(SUM(l.quantity),0) AS registered,"
                        + "COALESCE(SUM(CASE WHEN t.status='SUCCEEDED' THEN l.quantity ELSE 0 END),0) AS restored "
                        + "FROM order_detail d LEFT JOIN inventory_return_receipt_line l ON l.order_detail_id=d.id "
                        + "LEFT JOIN inventory_return_receipt r ON r.receipt_id=l.receipt_id "
                        + "LEFT JOIN inventory_recovery_task t ON t.order_id=d.order_id "
                        + "AND t.reason=CONCAT('RETURN_RECEIVED:',r.receipt_id) "
                        + "WHERE d.order_id=? AND d.merchant_id=? GROUP BY d.id,d.item_id,d.sku_id,d.name,d.num ORDER BY d.id",
                orderId, merchantId);
        List<ReturnReceiptLineVO> result = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Long sku = asLong(row.get("sku_id"));
            if (!matchesDeduction(row, original.get(sku))) continue;
            ReturnReceiptLineVO line = new ReturnReceiptLineVO();
            line.setOrderDetailId(String.valueOf(row.get("id")));
            line.setSkuId(sku.toString());
            line.setName((String) row.get("name"));
            line.setOrdered(((Number) row.get("num")).intValue());
            line.setRegistered(((Number) row.get("registered")).intValue());
            line.setRestored(((Number) row.get("restored")).intValue());
            line.setRemaining(Math.max(0, line.getOrdered() - line.getRegistered()));
            result.add(line);
        }
        return result;
    }

    private ReturnReceiptDTO.Result receiveLocked(long orderId,long merchantId,String key,TreeMap<Long,Integer> quantities,String hash) {
        lockClosedShipment(orderId,merchantId); // Serializes different receipt keys, including concurrent partial returns.
        List<Map<String,Object>> existing=jdbc.queryForList("SELECT receipt_id,payload_hash FROM inventory_return_receipt "
                + "WHERE merchant_id=? AND receipt_key=? FOR UPDATE",merchantId,key);
        if (!existing.isEmpty()) {
            if (!hash.equals(existing.get(0).get("payload_hash"))) throw new IllegalStateException("同一收货幂等键的内容不一致");
            return result(orderId,String.valueOf(existing.get(0).get("receipt_id")));
        }
        Map<Long,Map<String,Object>> owned=new HashMap<>();
        for (Map<String,Object> row:jdbc.queryForList("SELECT id,merchant_id,item_id,sku_id,num FROM order_detail WHERE order_id=?",orderId)) {
            owned.put(asLong(row.get("id")),row);
        }
        for (Long id:quantities.keySet()) {
            if (!owned.containsKey(id) || !Long.valueOf(merchantId).equals(asLong(owned.get(id).get("merchant_id")))) {
                throw new SecurityException("订单行不存在或不属于当前商家");
            }
        }
        List<Map<String,Object>> approval=jdbc.queryForList("SELECT global_xid FROM inventory_return_authorization WHERE order_id=? AND merchant_id=?",orderId,merchantId);
        if (approval.isEmpty()) throw new IllegalArgumentException("必须先批准退货，收货不能替代审核");
        if (!recovery.globalCommitted((String)approval.get(0).get("global_xid"))) throw new IllegalStateException("退货授权全局事务待核验");
        List<String> snapshots=jdbc.query("SELECT deduct_payload FROM sku_order_inventory WHERE order_id=?",(row,index)->row.getString(1),orderId);
        if (snapshots.isEmpty()) throw new IllegalArgumentException("历史订单缺少可靠 SKU 扣减快照，需要人工对账");
        Map<Long,InventoryCommandLineDTO> originalLines=originalLines(snapshots.get(0));
        String receiptId=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO inventory_return_receipt (receipt_id,merchant_id,receipt_key,order_id,payload_hash,global_xid) VALUES (?,?,?,?,?,?)",
                receiptId,merchantId,key,orderId,hash,RootContext.getXID());
        for (Map.Entry<Long,Integer> received:quantities.entrySet()) {
            Map<String,Object> row=owned.get(received.getKey());
            Long sku=asLong(row.get("sku_id"));
            InventoryCommandLineDTO deduction=originalLines.get(sku);
            if (sku==null || !matchesDeduction(row, deduction)) {
                throw new IllegalArgumentException("订单行的原始 SKU 或数量无法核验");
            }
            Long returned=jdbc.queryForObject("SELECT COALESCE(SUM(l.quantity),0) FROM inventory_return_receipt_line l "
                    + "JOIN inventory_return_receipt r ON r.receipt_id=l.receipt_id WHERE r.order_id=? AND l.order_line_ref=?",
                    Long.class,orderId,deduction.getOrderLineRef());
            if (Objects.requireNonNull(returned)+received.getValue()>deduction.getNum()) throw new IllegalArgumentException("累计收货数量超过原始扣减数量");
            jdbc.update("INSERT INTO inventory_return_receipt_line (line_id,receipt_id,order_detail_id,order_line_ref,item_id,sku_id,quantity) "
                    + "VALUES (?,?,?,?,?,?,?)",UUID.randomUUID().toString(),receiptId,received.getKey(),deduction.getOrderLineRef(),
                    deduction.getItemId(),sku,received.getValue());
        }
        recovery.enqueueReturnReceipt(receiptId);
        return result(orderId,receiptId);
    }
    private void lockClosedShipment(long orderId) { lockClosedShipment(orderId,null); }
    private void lockClosedShipment(long orderId,Long merchantId) {
        List<Map<String,Object>> orders=jdbc.queryForList("SELECT status,order_type,consign_time FROM `order` WHERE id=? FOR UPDATE",orderId);
        if (orders.size() != 1) throw new IllegalArgumentException("订单不存在");
        Map<String,Object> order = orders.get(0);
        if ((order.get("order_type") != null && !Integer.valueOf(1).equals(order.get("order_type")))
                || order.get("consign_time") == null) {
            throw new IllegalArgumentException("仅支持普通已发货订单退货收货");
        }
        if (Integer.valueOf(5).equals(order.get("status"))) return;
        boolean closedPackage = merchantId != null && !jdbc.queryForList(
                "SELECT id FROM order_store_package WHERE order_id=? AND merchant_id=? AND status=5",
                Long.class, orderId, merchantId).isEmpty();
        if (!closedPackage) throw new IllegalArgumentException("订单或本店包裹尚未退款关闭");
    }
    private ReturnReceiptDTO.Result result(long orderId,String receiptId) {
        Map<String,Object> task=jdbc.queryForMap("SELECT operation_key,status FROM inventory_recovery_task WHERE order_id=? AND reason=?",
                orderId,"RETURN_RECEIVED:"+receiptId);
        var result=new ReturnReceiptDTO.Result(); result.setReceiptId(receiptId);
        result.setOperationKey(String.valueOf(task.get("operation_key"))); result.setStatus(String.valueOf(task.get("status"))); return result;
    }
    private static TreeMap<Long,Integer> quantities(ReturnReceiptDTO input) {
        if (input==null || input.getLines()==null || input.getLines().isEmpty() || input.getLines().size()>100) throw new IllegalArgumentException("收货需要 1–100 条明细");
        TreeMap<Long,Integer> result=new TreeMap<>();
        for (ReturnReceiptDTO.Line line:input.getLines()) {
            if (line==null || line.getOrderDetailId()==null || line.getOrderDetailId()<=0 || line.getQuantity()==null
                    || line.getQuantity()<=0 || result.put(line.getOrderDetailId(),line.getQuantity())!=null) throw new IllegalArgumentException("收货数量无效或订单行重复");
        }
        return result;
    }
    private static void requireActor(Long merchantId) { if (merchantId==null || merchantId<=0) throw new SecurityException("需要可信商家身份"); }
    private static Long asLong(Object value) { return value==null ? null : ((Number)value).longValue(); }
    private Map<Long,InventoryCommandLineDTO> originalLines(String body) {
        Map<Long,InventoryCommandLineDTO> lines = new HashMap<>();
        for (InventoryCommandLineDTO line : decode(body).getLines()) lines.put(line.getSkuId(), line);
        return lines;
    }
    private static boolean matchesDeduction(Map<String,Object> row, InventoryCommandLineDTO deduction) {
        return deduction != null && deduction.getItemId().equals(asLong(row.get("item_id")))
                && deduction.getNum().equals(((Number)row.get("num")).intValue());
    }
    private InventoryCommandDTO decode(String body) {
        try { return json.readValue(body,InventoryCommandDTO.class); }
        catch (JsonProcessingException error) { throw new IllegalStateException("订单库存快照损坏",error); }
    }
    private String hash(long orderId,TreeMap<Long,Integer> quantities) {
        try {
            Map<String,Object> normalized=new TreeMap<>(); normalized.put("order",orderId); normalized.put("lines",quantities);
            byte[] bytes=MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(normalized));
            StringBuilder hex=new StringBuilder(); for (byte value:bytes) hex.append(String.format("%02x",value & 0xff)); return hex.toString();
        } catch (GeneralSecurityException | JsonProcessingException error) { throw new IllegalStateException(error); }
    }
}
