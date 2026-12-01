package com.hmall.item.inventory;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.api.dto.InventoryCommandDTO;
import com.hmall.api.dto.InventoryCommandLineDTO;
import com.hmall.api.dto.InventoryCommandResultDTO;
import com.hmall.common.connector.ConnectorAccessContext;
import com.hmall.item.service.StoreOperatingGuard;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Narrow Mall Work boundary; caller identity and merchant scope come from the signed credential registry. */
@Service
public class ConnectorInventoryCommandService {
    private static final TypeReference<Map<String, Object>> RESULT_TYPE = new TypeReference<Map<String, Object>>() { };

    private final InventoryCommandService commands;
    private final JdbcTemplate jdbc;
    private final ConnectorInventorySourceAuthorizer sourceAuthorizer;
    private final java.util.function.LongConsumer lockOperatingStore;
    private final ObjectMapper json = new ObjectMapper();

    @Autowired
    public ConnectorInventoryCommandService(InventoryCommandService commands, JdbcTemplate jdbc,
                                            ConnectorInventorySourceAuthorizer sourceAuthorizer) {
        this(commands,jdbc,sourceAuthorizer,merchant -> StoreOperatingGuard.lockActiveShop(jdbc,merchant));
    }

    ConnectorInventoryCommandService(InventoryCommandService commands, JdbcTemplate jdbc,
                                     ConnectorInventorySourceAuthorizer sourceAuthorizer,
                                     java.util.function.LongConsumer lockOperatingStore) {
        this.commands = Objects.requireNonNull(commands, "commands");
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.sourceAuthorizer = Objects.requireNonNull(sourceAuthorizer, "sourceAuthorizer");
        this.lockOperatingStore = Objects.requireNonNull(lockOperatingStore, "lockOperatingStore");
    }

    /** Test/legacy construction is intentionally fail-closed because it has no source-authority client. */
    public ConnectorInventoryCommandService(InventoryCommandService commands, JdbcTemplate jdbc) {
        this.commands = Objects.requireNonNull(commands, "commands");
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.sourceAuthorizer = null;
        this.lockOperatingStore = merchant -> { throw new InventoryAuthorizationException("未核验店铺经营状态"); };
    }

    @org.springframework.transaction.annotation.Transactional
    public InventoryCommandResultDTO execute(ConnectorAccessContext access, InventoryCommandDTO command) {
        requireScope(access, "inventory:write");
        if (command == null || !List.of("RECEIVE", "ADJUST").contains(command.getOperationType())) {
            throw new IllegalArgumentException("仅允许 Mall Work 收货或库存调整");
        }
        if (command.getMerchantId() != null || command.getRequestOrigin() != null
                || command.getOriginClientId() != null) {
            throw new IllegalArgumentException("商家与来源身份由签名凭据确定");
        }
        if (access.getKeyId().length() > 64 || command.getLines() == null || command.getLines().isEmpty()) {
            throw new IllegalArgumentException("无效的 connector 库存命令");
        }

        command.setMerchantId(access.getMerchantId());
        command.setRequestOrigin("MALLWORK_AGENT");
        command.setOriginClientId(access.getKeyId());
        if (command.getActorUserId() == null || command.getActorUserId() <= 0) {
            throw new InventoryAuthorizationException("库存命令必须提供当前操作者身份");
        }
        if (sourceAuthorizer == null) {
            throw new InventoryAuthorizationException("当前操作者的 ZMall 库存权限未核验");
        }
        sourceAuthorizer.requireCurrentPermission(command.getActorUserId(), access.getMerchantId(),
                command.getOperationType(), command.getOperationKey());
        lockOperatingStore.accept(access.getMerchantId());
        for (InventoryCommandLineDTO line : command.getLines()) {
            if (line == null || line.getSkuId() == null || line.getSkuId() <= 0) {
                throw new IllegalArgumentException("库存命令必须指定有效 SKU");
            }
            List<Long> productIds = jdbc.query(
                    "SELECT spu_id FROM sku WHERE id = ?",
                    (row, rowNum) -> row.getLong("spu_id"), line.getSkuId());
            if (productIds.size() != 1) throw new IllegalArgumentException("SKU 不存在");
            line.setItemId(productIds.get(0));
        }
        return commands.execute(command);
    }

    /** Returns the same opaque not-found response for absent and other connector's operations. */
    public Map<String, Object> status(ConnectorAccessContext access, String operationKey,
                                     String operationType, Long actorUserId) {
        requireScope(access, "inventory:write");
        if (operationKey == null || !operationKey.matches("[A-Za-z0-9:_./-]{1,128}")
                || !List.of("RECEIVE", "ADJUST").contains(operationType)
                || actorUserId == null || actorUserId <= 0) {
            throw new IllegalArgumentException("无效的库存操作查证参数");
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT payload_hash, status, result_json, confirmation_id, confirmation_hash, actor_user_id "
                        + "FROM inventory_operation "
                        + "WHERE operation_key=? AND operation_type=? AND request_origin='MALLWORK_AGENT' "
                        + "AND origin_client_id=? AND actor_user_id=?",
                operationKey, operationType, access.getKeyId(), actorUserId);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("found", !rows.isEmpty());
        response.put("operationKey", operationKey);
        response.put("operationType", operationType);
        if (rows.isEmpty()) return response;
        if (rows.size() != 1) throw new IllegalStateException("库存操作幂等约束被破坏");
        Map<String, Object> row = rows.get(0);
        response.put("payloadHash", row.get("payload_hash"));
        response.put("status", row.get("status"));
        response.put("confirmationId", row.get("confirmation_id"));
        response.put("confirmationHash", row.get("confirmation_hash"));
        response.put("actorUserId", row.get("actor_user_id"));
        Object result = row.get("result_json");
        if (result != null) {
            try {
                response.put("result", json.readValue(String.valueOf(result), RESULT_TYPE));
            } catch (Exception error) {
                throw new IllegalStateException("库存操作结果无法解析", error);
            }
        }
        return response;
    }

    private static void requireScope(ConnectorAccessContext access, String scope) {
        if (access == null || !access.allows(scope)) {
            throw new ConnectorRequestAuthenticatorScopeException();
        }
    }

    public static final class ConnectorRequestAuthenticatorScopeException extends RuntimeException { }
}
