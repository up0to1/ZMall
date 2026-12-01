package com.hmall.item.replenishment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.hmall.api.dto.InventoryCommandDTO;
import com.hmall.api.dto.InventoryCommandLineDTO;
import com.hmall.common.connector.ConnectorAccessContext;
import com.hmall.item.inventory.ConnectorInventoryCommandService;
import com.hmall.item.inventory.ConnectorReadService;
import com.hmall.item.inventory.SignedConnectorInventorySourceAuthorizer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

@Service
public class AgentConnectorService {
    private final JdbcTemplate jdbc;
    private final MerchantReplenishmentService business;
    private final ConnectorReadService reads;
    private final SignedConnectorInventorySourceAuthorizer authority;
    private final ConnectorInventoryCommandService inventory;
    private final ObjectMapper json;

    public AgentConnectorService(JdbcTemplate jdbc, MerchantReplenishmentService business,
            ConnectorReadService reads, SignedConnectorInventorySourceAuthorizer authority,
            ConnectorInventoryCommandService inventory, ObjectMapper json) {
        this.jdbc = jdbc;
        this.business = business;
        this.reads = reads;
        this.authority = authority;
        this.inventory = inventory;
        this.json = json.copy().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    }

    public Map<String, Object> query(ConnectorAccessContext access, JsonNode request) {
        exact(request, Set.of("action", "actorUserId", "requestId", "cursor", "limit"),
                Set.of("action", "actorUserId", "requestId"));
        String action = text(request, "action", 40);
        long actor = positive(request, "actorUserId");
        String correlation = identifier(request, "requestId");
        String cursor = request.hasNonNull("cursor") ? text(request, "cursor", 1024) : null;
        int limit = request.has("limit") ? quantity(request, "limit", true) : 100;
        if (limit > 100) throw new IllegalArgumentException("查询分页上限为 100");
        if ("catalog".equals(action)) {
            requireScope(access, "catalog:read");
            authority.requireCurrentPermission(actor, access.getMerchantId(), "CATALOG_READ", correlation);
            return reads.catalog(access, cursor, limit);
        }
        requireScope(access, "inventory:read");
        authority.requireCurrentPermission(actor, access.getMerchantId(), "INVENTORY_READ", correlation);
        switch (action) {
            case "inventory": return reads.inventory(access, cursor, limit);
            case "replenishment":
                requireScope(access, "sales:read");
                requireScope(access, "catalog:read");
                authority.requireCurrentPermission(actor, access.getMerchantId(), "SALES_READ", correlation);
                authority.requireCurrentPermission(actor, access.getMerchantId(), "CATALOG_READ", correlation);
                return business.overviewPage(access.getMerchantId(), actor, access.getKeyId(), cursor, limit);
            case "purchases": return Map.of("items", business.purchases(access.getMerchantId()));
            case "receipts":
                requireScope(access, "receipts:read");
                return Map.of("items", business.receipts(access.getMerchantId()));
            default: throw new IllegalArgumentException("未知 Agent 查询");
        }
    }

    @Transactional
    public Map<String, Object> execute(ConnectorAccessContext access, JsonNode request) {
        requireScope(access, "inventory:write");
        exact(request, Set.of("action", "actorUserId", "operationKey", "confirmationId", "confirmationHash", "payload"),
                Set.of("action", "actorUserId", "operationKey", "confirmationId", "confirmationHash", "payload"));
        long actor = positive(request, "actorUserId");
        String action = text(request, "action", 40);
        String operationKey = identifier(request, "operationKey");
        String confirmation = identifier(request, "confirmationId");
        String confirmationHash = text(request, "confirmationHash", 64);
        if (!confirmationHash.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("确认摘要无效");
        JsonNode payload = request.get("payload");
        String permission;
        switch (action) {
            case "purchase.register": permission = "PURCHASE_REGISTER"; break;
            case "purchase.cancel": permission = "PURCHASE_CANCEL"; break;
            case "receipt.allocate": permission = "RECEIPT_ALLOCATE"; break;
            case "inventory.receive": permission = "RECEIVE"; break;
            case "inventory.adjust": permission = "ADJUST"; break;
            default: throw new IllegalArgumentException("未知 Agent 写操作");
        }
        authority.requireCurrentPermission(actor, access.getMerchantId(), permission, operationKey);
        String digest = digest(request);
        String commandId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO merchant_agent_commands(command_id,merchant_id,source_client_id,operation_key,"
                        + "actor_user_id,action,confirmation_id,confirmation_hash,payload_hash,status) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,'PENDING') ON DUPLICATE KEY UPDATE payload_hash=payload_hash",
                commandId, access.getMerchantId(), access.getKeyId(), operationKey, actor, action,
                confirmation, confirmationHash, digest);
        List<Map<String, Object>> found = jdbc.queryForList(
                "SELECT command_id,actor_user_id,payload_hash,status,result_json FROM merchant_agent_commands "
                        + "WHERE merchant_id=? AND source_client_id=? AND operation_key=? FOR UPDATE",
                access.getMerchantId(), access.getKeyId(), operationKey);
        if (found.size() != 1 || !digest.equals(found.get(0).get("payload_hash"))
                || actor != ((Number) found.get(0).get("actor_user_id")).longValue()) {
            throw new IllegalStateException("幂等请求身份或内容冲突");
        }
        Map<String, Object> row = found.get(0);
        if ("SUCCEEDED".equals(row.get("status"))) return decode(String.valueOf(row.get("result_json")));
        Map<String, Object> result = apply(access, actor, action, operationKey, confirmation, confirmationHash, payload);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("command_id", row.get("command_id"));
        response.put("operation_key", operationKey);
        response.put("action", action);
        response.put("confirmation_id", confirmation);
        response.put("confirmation_hash", confirmationHash);
        response.put("status", "SUCCEEDED");
        response.put("result", result);
        jdbc.update("UPDATE merchant_agent_commands SET status='SUCCEEDED',result_json=?,completed_at=CURRENT_TIMESTAMP(6) "
                + "WHERE command_id=?", encode(response), row.get("command_id"));
        return response;
    }

    public Map<String, Object> status(ConnectorAccessContext access, JsonNode request) {
        requireScope(access, "inventory:write");
        exact(request, Set.of("actorUserId", "operationKey", "confirmationId", "confirmationHash"),
                Set.of("actorUserId", "operationKey", "confirmationId", "confirmationHash"));
        List<Map<String, Object>> found = jdbc.queryForList(
                "SELECT result_json FROM merchant_agent_commands WHERE merchant_id=? AND source_client_id=? "
                        + "AND operation_key=? AND actor_user_id=? AND confirmation_id=? AND confirmation_hash=? "
                        + "AND status='SUCCEEDED'",
                access.getMerchantId(), access.getKeyId(), identifier(request, "operationKey"),
                positive(request, "actorUserId"), identifier(request, "confirmationId"), text(request, "confirmationHash", 64));
        return found.isEmpty() ? Map.of("found", false)
                : Map.of("found", true, "operation", decode(String.valueOf(found.get(0).get("result_json"))));
    }

    private Map<String, Object> apply(ConnectorAccessContext access, long actor, String action, String key,
            String confirmation, String hash, JsonNode payload) {
        long merchant = access.getMerchantId();
        String client = access.getKeyId();
        if ("purchase.register".equals(action)) {
            exact(payload, Set.of("sku_id", "ordered_qty", "eta_at"), Set.of("sku_id", "ordered_qty", "eta_at"));
            return business.registerPurchase(merchant, actor, positive(payload, "sku_id"),
                    quantity(payload, "ordered_qty", true), LocalDateTime.parse(text(payload, "eta_at", 40)), key, client, confirmation, hash);
        }
        if ("purchase.cancel".equals(action)) {
            exact(payload, Set.of("purchase_id", "expected_revision"), Set.of("purchase_id", "expected_revision"));
            return business.cancelPurchase(merchant, actor, identifier(payload, "purchase_id"),
                    positive(payload, "expected_revision"), key, client, confirmation, hash);
        }
        if ("receipt.allocate".equals(action)) {
            Set<String> fields = Set.of("purchase_id", "purchase_line_id", "receipt_line_id", "quantity", "expected_revision");
            exact(payload, fields, fields);
            return business.allocateReceipt(merchant, actor, identifier(payload, "purchase_id"),
                    identifier(payload, "purchase_line_id"), identifier(payload, "receipt_line_id"),
                    quantity(payload, "quantity", true), positive(payload, "expected_revision"), key, client, confirmation, hash);
        }
        String quantityField = "inventory.receive".equals(action) ? "quantity" : "target_qty";
        Set<String> fields = Set.of("sku_id", quantityField, "expected_revision", "reason");
        exact(payload, fields, fields);
        long skuId = positive(payload, "sku_id");
        long revision = nonnegative(payload, "expected_revision");
        InventoryCommandDTO command = new InventoryCommandDTO();
        command.setOperationKey(key);
        command.setOperationType("inventory.receive".equals(action) ? "RECEIVE" : "ADJUST");
        command.setActorUserId(actor);
        command.setConfirmationId(confirmation);
        command.setConfirmationHash(hash);
        command.setReasonCode("MALLWORK_AGENT");
        command.setReasonText(text(payload, "reason", 500));
        command.setExpectedRevisions(Map.of(Long.toString(skuId), revision));
        InventoryCommandLineDTO line = new InventoryCommandLineDTO();
        line.setSkuId(skuId);
        line.setOrderLineRef("agent:" + confirmation + ":" + skuId);
        line.setNum(quantity(payload, quantityField, "inventory.receive".equals(action)));
        command.setLines(List.of(line));
        return json.convertValue(inventory.execute(access, command), Map.class);
    }

    private static void requireScope(ConnectorAccessContext access, String scope) {
        if (access == null || !access.allows(scope) || access.getKeyId().length() > 64) {
            throw new SecurityException("Connector 权限不足");
        }
    }

    private static void exact(JsonNode node, Set<String> allowed, Set<String> required) {
        if (node == null || !node.isObject()) throw new IllegalArgumentException("请求必须为对象");
        java.util.Set<String> keys = new java.util.HashSet<>();
        node.fieldNames().forEachRemaining(keys::add);
        if (!allowed.containsAll(keys) || !keys.containsAll(required)) throw new IllegalArgumentException("请求字段无效");
    }

    private static String text(JsonNode node, String field, int limit) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank() || value.asText().length() > limit) {
            throw new IllegalArgumentException("无效字段: " + field);
        }
        return value.asText();
    }

    private static String identifier(JsonNode node, String field) {
        String value = text(node, field, 128);
        if (!value.matches("[A-Za-z0-9:_./-]{1,128}")) throw new IllegalArgumentException("无效标识: " + field);
        return value;
    }

    private static long nonnegative(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong() || value.asLong() < 0) {
            throw new IllegalArgumentException("无效整数: " + field);
        }
        return value.asLong();
    }

    private static long positive(JsonNode node, String field) {
        long value = nonnegative(node, field);
        if (value == 0) throw new IllegalArgumentException("必须为正整数: " + field);
        return value;
    }

    private static int quantity(JsonNode node, String field, boolean positive) {
        return Math.toIntExact(positive ? positive(node, field) : nonnegative(node, field));
    }

    private String digest(JsonNode request) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(
                    encode(json.convertValue(request, TreeMap.class)).getBytes(StandardCharsets.UTF_8));
            StringBuilder encoded = new StringBuilder();
            for (byte value : bytes) encoded.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xff));
            return encoded.toString();
        } catch (Exception error) { throw new IllegalStateException("请求摘要失败", error); }
    }

    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception error) { throw new IllegalStateException("操作结果编码失败", error); }
    }

    private Map<String, Object> decode(String value) {
        try { return json.readValue(value, Map.class); }
        catch (Exception error) { throw new IllegalStateException("操作结果损坏", error); }
    }
}
