package com.hmall.item.inventory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.hmall.api.dto.InventoryCommandDTO;
import com.hmall.api.dto.InventoryCommandLineDTO;
import com.hmall.api.dto.InventoryCommandResultDTO;
import io.seata.core.context.RootContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/** All quantities, movements, receipts and outbox facts share one database transaction. */
@Service
public class InventoryCommandService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    public InventoryCommandService(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactions);
    }

    public InventoryCommandResultDTO execute(InventoryCommandDTO input) {
        validate(input);
        String hash = payloadHash(input);
        return transactions.execute(status -> apply(input, hash));
    }

    private InventoryCommandResultDTO apply(InventoryCommandDTO input, String hash) {
        String type = input.getOperationType();
        String xid = RootContext.getXID();
        String requestOrigin = input.getRequestOrigin() == null ? "LEGACY" : input.getRequestOrigin();
        // Seata 1.5 AT rejects even a no-op assignment to the primary key; preserve a non-key field instead.
        jdbc.update("INSERT INTO inventory_operation (operation_key, operation_type, payload_hash, status, global_xid, "
                        + "actor_user_id, request_origin, origin_client_id, confirmation_id, confirmation_hash, reason_code, reason_text) "
                        + "VALUES (?, ?, ?, 'PENDING', ?, ?, ?, ?, ?, ?, ?, ?) "
                        + "ON DUPLICATE KEY UPDATE payload_hash = payload_hash",
                input.getOperationKey(), type, hash, xid, input.getActorUserId(), requestOrigin,
                input.getOriginClientId(), input.getConfirmationId(), input.getConfirmationHash(),
                input.getReasonCode(), input.getReasonText());
        Map<String, Object> operation = jdbc.queryForMap("SELECT id, payload_hash, status, result_json "
                + "FROM inventory_operation WHERE operation_key = ? AND operation_type = ? FOR UPDATE",
                input.getOperationKey(), type);
        if (!hash.equals(operation.get("payload_hash"))) {
            throw new InventoryConflictException("同一幂等键的请求内容不一致");
        }
        if ("SUCCEEDED".equals(operation.get("status"))) {
            return decodeResult(String.valueOf(operation.get("result_json")));
        }
        long operationId = number(operation, "id");
        List<InventoryCommandLineDTO> lines = new ArrayList<>(input.getLines());
        lines.sort(Comparator.comparing(InventoryCommandLineDTO::getSkuId)
                .thenComparing(InventoryCommandLineDTO::getOrderLineRef));

        // Parent first, then SKU, both in stable order: concurrent variants cannot lose the SPU total.
        Map<Long, Map<String, Object>> items = new TreeMap<>();
        for (Long itemId : lines.stream().map(InventoryCommandLineDTO::getItemId).collect(Collectors.toCollection(TreeSet::new))) {
            List<Map<String, Object>> found = jdbc.queryForList(
                    "SELECT id, status, creater, item_type FROM item WHERE id = ? FOR UPDATE", itemId);
            if (found.isEmpty()) throw new IllegalArgumentException("商品不存在");
            Map<String, Object> item = found.get(0);
            if (("RECEIVE".equals(type) || "ADJUST".equals(type) || "LEGACY_ADJUST".equals(type) || "SET_STATUS".equals(type))
                    && !Objects.equals(input.getMerchantId(), item.get("creater") == null ? null : number(item, "creater"))) {
                throw new InventoryAuthorizationException("无权修改其他商家的库存");
            }
            if ("RECEIVE".equals(type) || "ADJUST".equals(type)) {
                InventoryTargetEligibility.requireParent(integer(item.get("item_type")), integer(item.get("status")));
            }
            if ("DEDUCT".equals(type) && (number(item, "status") != 1 ||
                    item.get("item_type") == null || number(item, "item_type") != 1)) {
                throw new IllegalArgumentException("商品不可售或商品类型不支持 SKU 库存扣减");
            }
            if ("SET_STATUS".equals(type) || "LEGACY_ADJUST".equals(type)) {
                Integer itemType = jdbc.queryForObject("SELECT item_type FROM item WHERE id=?", Integer.class, itemId);
                Object parentStatus=item.get("status");
                if (!Integer.valueOf(1).equals(itemType) || !(parentStatus instanceof Number)
                        || !Arrays.asList(1,2).contains(((Number)parentStatus).intValue())) {
                    throw new IllegalArgumentException("秒杀、未知或已删除商品不支持此规格操作");
                }
                if ("LEGACY_ADJUST".equals(type) && !Long.valueOf(1).equals(jdbc.queryForObject(
                        "SELECT COUNT(*) FROM sku WHERE spu_id=?", Long.class, itemId))) {
                    throw new IllegalArgumentException("SKU_REQUIRED：多规格商品必须明确指定 SKU");
                }
            }
            items.put(itemId, item);
        }
        Map<Long, Map<String, Object>> skus = new TreeMap<>();
        for (Long skuId : lines.stream().map(InventoryCommandLineDTO::getSkuId).collect(Collectors.toCollection(TreeSet::new))) {
            List<Map<String, Object>> found = jdbc.queryForList("SELECT id, spu_id, stock, status, revision FROM sku WHERE id = ? FOR UPDATE", skuId);
            if (found.isEmpty()) throw new IllegalArgumentException("SKU 不存在");
            Map<String, Object> sku = found.get(0);
            if ("RECEIVE".equals(type) || "ADJUST".equals(type)) {
                InventoryTargetEligibility.requireSkuStatus(integer(sku.get("status")));
            }
            Long expected = input.getExpectedRevisions() == null ? null : input.getExpectedRevisions().get(skuId.toString());
            if (expected != null && expected != number(sku, "revision")) {
                throw new InventoryConflictException("SKU 库存版本已变化");
            }
            if (("ADJUST".equals(type) || "LEGACY_ADJUST".equals(type) || "SET_STATUS".equals(type)) && expected == null) {
                throw new IllegalArgumentException("调整库存或规格状态必须提供版本");
            }
            skus.put(skuId, sku);
        }
        String receiptId = "RECEIVE".equals(type) ? UUID.randomUUID().toString() : null;
        if (receiptId != null) {
            jdbc.update("INSERT INTO inventory_receipt (receipt_id, merchant_id, receipt_key, operation_id) VALUES (?, ?, ?, ?)",
                    receiptId, input.getMerchantId(), input.getOperationKey(), operationId);
        }
        Map<String, Long> revisions = new TreeMap<>();
        String observedAt = Instant.now().toString();
        for (InventoryCommandLineDTO line : lines) {
            Map<String, Object> sku = skus.get(line.getSkuId());
            if (number(sku, "spu_id") != line.getItemId()) throw new IllegalArgumentException("SKU 不属于指定商品");
            int before = Math.toIntExact(number(sku, "stock"));
            int delta;
            Long originalMovementId = null;
            switch (type) {
                case "DEDUCT":
                    if (number(sku, "status") != 1 || before < line.getNum()) {
                        throw new IllegalArgumentException("SKU 不可售或库存不足");
                    }
                    delta = -line.getNum();
                    break;
                case "RESTORE":
                    originalMovementId = originalMovement(input, line);
                    delta = line.getNum();
                    break;
                case "RECEIVE": delta = line.getNum(); break;
                case "ADJUST":
                case "LEGACY_ADJUST": delta = Math.subtractExact(line.getNum(), before); break;
                case "SET_STATUS": delta = 0; break;
                default: throw new IllegalArgumentException("未知库存操作");
            }
            int after = Math.addExact(before, delta);
            if (after < 0) throw new IllegalArgumentException("库存不能为负");
            long oldRevision = number(sku, "revision");
            long newRevision = Math.addExact(oldRevision, 1L);
            int skuStatus = "SET_STATUS".equals(type) ? line.getNum() : Math.toIntExact(number(sku,"status"));
            int updated = jdbc.update("UPDATE sku SET stock = ?, status = ?, revision = ? WHERE id = ? AND revision = ?",
                    after, skuStatus, newRevision, line.getSkuId(), oldRevision);
            if (updated != 1) throw new InventoryConflictException("库存发生并发变化");
            jdbc.update("INSERT INTO inventory_movement "
                    + "(operation_id, order_line_ref, item_id, sku_id, delta, before_qty, after_qty, revision, original_movement_id) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", operationId, line.getOrderLineRef(), line.getItemId(),
                    line.getSkuId(), delta, before, after, newRevision, originalMovementId);
            if (receiptId != null) {
                jdbc.update("INSERT INTO inventory_receipt_line (line_id, receipt_id, item_id, sku_id, quantity, inventory_revision) "
                        + "VALUES (?, ?, ?, ?, ?, ?)", UUID.randomUUID().toString(), receiptId,
                        line.getItemId(), line.getSkuId(), line.getNum(), newRevision);
            }
            Map<String, Object> payload = new TreeMap<>();
            payload.put("external_sku_id", line.getSkuId().toString());
            payload.put("available_qty", skuStatus == 1 ? after : 0);
            payload.put("stock_qty", after); payload.put("enabled", skuStatus == 1);
            payload.put("revision", newRevision);
            payload.put("observed_at", observedAt); payload.put("quality", "ready");
            if (receiptId != null) payload.put("receipt_id", receiptId);
            Object creator = items.get(line.getItemId()).get("creater");
            jdbc.update("INSERT INTO connector_outbox (event_id, event_type, merchant_id, resource_id, resource_revision, global_xid, payload) "
                    + "VALUES (?, 'inventory.level.changed', ?, ?, ?, ?, ?)", UUID.randomUUID().toString(),
                    creator == null ? 0L : ((Number) creator).longValue(), line.getSkuId().toString(), newRevision, xid, encode(payload));
            sku.put("stock", after); sku.put("status", skuStatus); sku.put("revision", newRevision);
            revisions.put(line.getSkuId().toString(), newRevision);
        }
        for (Long itemId : items.keySet()) {
            Long total = jdbc.queryForObject("SELECT COALESCE(SUM(stock), 0) FROM sku WHERE spu_id = ? AND status = 1", Long.class, itemId);
            jdbc.update("UPDATE item SET stock = ? WHERE id = ?", Math.toIntExact(Objects.requireNonNull(total)), itemId);
            if ("SET_STATUS".equals(type)) {
                var product = new com.hmall.item.domain.po.Item().setId(itemId)
                        .setCreater(number(items.get(itemId),"creater"))
                        .setStatus(Math.toIntExact(number(items.get(itemId),"status")));
                new CatalogRevisionWriter(jdbc).record(product);
            } else {
                new com.hmall.item.cache.ItemCacheVersionWriter(jdbc).record(itemId,false);
            }
        }
        InventoryCommandResultDTO result = new InventoryCommandResultDTO();
        result.setOperationId(operationId); result.setStatus("SUCCEEDED");
        result.setResourceRevisions(revisions); result.setReceiptRef(receiptId); result.setObservedAt(observedAt);
        jdbc.update("UPDATE inventory_operation SET status = 'SUCCEEDED', result_json = ? WHERE id = ?", encode(result), operationId);
        return result;
    }

    private long originalMovement(InventoryCommandDTO command, InventoryCommandLineDTO line) {
        List<Map<String, Object>> found = jdbc.queryForList("SELECT m.id, m.delta, m.item_id, m.sku_id FROM inventory_movement m "
                + "JOIN inventory_operation o ON o.id = m.operation_id WHERE o.operation_key = ? AND o.operation_type = 'DEDUCT' "
                + "AND o.status = 'SUCCEEDED' AND m.order_line_ref = ? FOR UPDATE",
                command.getOriginalOperationKey(), line.getOrderLineRef());
        if (found.size() != 1) throw new IllegalArgumentException("找不到原始扣减记录");
        Map<String, Object> original = found.get(0);
        if (number(original, "sku_id") != line.getSkuId() || number(original, "item_id") != line.getItemId()) {
            throw new IllegalArgumentException("恢复规格与原扣减不一致");
        }
        long id = number(original, "id");
        Long restored = jdbc.queryForObject("SELECT COALESCE(SUM(delta), 0) FROM inventory_movement WHERE original_movement_id = ?", Long.class, id);
        if (Math.addExact(Objects.requireNonNull(restored), line.getNum().longValue()) > -number(original, "delta")) {
            throw new IllegalArgumentException("累计恢复数量超过原始扣减");
        }
        return id;
    }

    private void validate(InventoryCommandDTO input) {
        if (input == null || input.getOperationKey() == null || !input.getOperationKey().matches("[A-Za-z0-9:_./-]{1,128}")) {
            throw new IllegalArgumentException("需要有效幂等键");
        }
        if (!Arrays.asList("DEDUCT", "RESTORE", "RECEIVE", "ADJUST", "LEGACY_ADJUST", "SET_STATUS").contains(input.getOperationType())) {
            throw new IllegalArgumentException("未知库存操作");
        }
        if (input.getLines() == null || input.getLines().isEmpty() || input.getLines().size() > 100) {
            throw new IllegalArgumentException("库存操作需要 1–100 条明细");
        }
        if ("LEGACY_ADJUST".equals(input.getOperationType()) && input.getLines().size()!=1) {
            throw new IllegalArgumentException("旧调整接口只允许单一规格");
        }
        if (("RECEIVE".equals(input.getOperationType()) || "ADJUST".equals(input.getOperationType())
                || "LEGACY_ADJUST".equals(input.getOperationType()) || "SET_STATUS".equals(input.getOperationType()))
                && (input.getMerchantId() == null || input.getMerchantId() <= 0)) {
            throw new IllegalArgumentException("人工入库和调整需要商家身份");
        }
        if ("RESTORE".equals(input.getOperationType()) && (input.getOriginalOperationKey() == null
                || !input.getOriginalOperationKey().matches("[A-Za-z0-9:_./-]{1,128}"))) {
            throw new IllegalArgumentException("恢复必须引用原扣减操作");
        }
        if ("MALLWORK_AGENT".equals(input.getRequestOrigin())) {
            if (!Arrays.asList("RECEIVE", "ADJUST").contains(input.getOperationType())
                    || input.getActorUserId() == null || input.getActorUserId() <= 0
                    || input.getOriginClientId() == null
                    || !input.getOriginClientId().matches("[A-Za-z0-9._-]{1,64}")
                    || input.getConfirmationId() == null
                    || !input.getConfirmationId().matches("[A-Fa-f0-9-]{32,36}")
                    || input.getConfirmationHash() == null
                    || !input.getConfirmationHash().matches("[a-f0-9]{64}")
                    || input.getReasonCode() == null
                    || !input.getReasonCode().matches("[A-Z][A-Z0-9_]{1,47}")
                    || input.getReasonText() == null || input.getReasonText().trim().isEmpty()
                    || input.getReasonText().length() > 256) {
                throw new IllegalArgumentException("Mall Work 库存操作缺少有效操作者或确认信息");
            }
            if (input.getExpectedRevisions() == null
                    || input.getLines().stream().anyMatch(line ->
                    !input.getExpectedRevisions().containsKey(line.getSkuId().toString()))) {
                throw new IllegalArgumentException("Mall Work 库存操作必须提供每个 SKU 的当前版本");
            }
        } else if ("ZMALL_UI".equals(input.getRequestOrigin())) {
            if (!Arrays.asList("RECEIVE", "ADJUST").contains(input.getOperationType())
                    || input.getActorUserId() == null || input.getActorUserId() <= 0
                    || input.getReasonCode() == null || !input.getReasonCode().matches("[A-Z][A-Z0-9_]{1,47}")
                    || (input.getReasonText() != null && input.getReasonText().length() > 256)) {
                throw new IllegalArgumentException("ZMall 后台库存操作缺少有效操作者或原因");
            }
        } else if (input.getRequestOrigin() != null) {
            throw new IllegalArgumentException("不支持的库存操作来源");
        }
        Set<String> lineIds = new HashSet<>();
        Set<Long> statusSkuIds = new HashSet<>();
        for (InventoryCommandLineDTO line : input.getLines()) {
            if (line == null || line.getItemId() == null || line.getItemId() <= 0 || line.getSkuId() == null || line.getSkuId() <= 0
                    || line.getNum() == null || line.getNum() < 0
                    || (line.getNum() == 0 && !"ADJUST".equals(input.getOperationType())
                        && !"LEGACY_ADJUST".equals(input.getOperationType()) && !"SET_STATUS".equals(input.getOperationType()))
                    || ("SET_STATUS".equals(input.getOperationType()) && line.getNum() > 1)
                    || ("SET_STATUS".equals(input.getOperationType()) && !statusSkuIds.add(line.getSkuId()))
                    || line.getOrderLineRef() == null || !line.getOrderLineRef().matches("[A-Za-z0-9:_./-]{1,128}")
                    || !lineIds.add(line.getOrderLineRef())) {
                throw new IllegalArgumentException("无效或重复库存明细");
            }
        }
        if (input.getExpectedRevisions() != null) {
            Set<String> skuIds = input.getLines().stream().map(line -> line.getSkuId().toString()).collect(Collectors.toSet());
            input.getExpectedRevisions().forEach((sku, revision) -> {
                if (!skuIds.contains(sku) || revision == null || revision < 0) throw new IllegalArgumentException("无效库存版本");
            });
        }
    }

    private String payloadHash(InventoryCommandDTO input) {
        Map<String, Object> normalized = new TreeMap<>();
        normalized.put("type", input.getOperationType()); normalized.put("original", input.getOriginalOperationKey());
        normalized.put("merchant", input.getMerchantId());
        normalized.put("expected", input.getExpectedRevisions() == null ? Collections.emptyMap() : input.getExpectedRevisions());
        List<InventoryCommandLineDTO> lines = new ArrayList<>(input.getLines());
        lines.sort(Comparator.comparing(InventoryCommandLineDTO::getOrderLineRef));
        normalized.put("lines", lines);
        // Keep the historical hash shape for old operations so deployments can replay them safely.
        if ("MALLWORK_AGENT".equals(input.getRequestOrigin())) {
            normalized.put("actor_user_id", input.getActorUserId());
            normalized.put("request_origin", input.getRequestOrigin());
            normalized.put("origin_client_id", input.getOriginClientId());
            normalized.put("confirmation_id", input.getConfirmationId());
            normalized.put("confirmation_hash", input.getConfirmationHash());
            normalized.put("reason_code", input.getReasonCode());
            normalized.put("reason_text", input.getReasonText());
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(encode(normalized).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte value : digest) hex.append(String.format("%02x", value & 0xff));
            return hex.toString();
        } catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }

    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException error) { throw new IllegalStateException("库存记录序列化失败", error); }
    }

    private InventoryCommandResultDTO decodeResult(String value) {
        try { return json.readValue(value, InventoryCommandResultDTO.class); }
        catch (JsonProcessingException error) { throw new IllegalStateException("库存结果记录损坏", error); }
    }

    private static long number(Map<String, Object> row, String key) {
        Object value=row.get(key);
        // Connector/J maps real TINYINT(1) flags to Boolean with its default tinyInt1isBit setting.
        return value instanceof Boolean ? ((Boolean)value?1L:0L) : ((Number)value).longValue();
    }

    private static Integer integer(Object value) {
        if (value instanceof Boolean) return (Boolean) value ? 1 : 0;
        return value instanceof Number ? ((Number) value).intValue() : null;
    }
}
