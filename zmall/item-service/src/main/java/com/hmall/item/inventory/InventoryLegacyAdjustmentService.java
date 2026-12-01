package com.hmall.item.inventory;

import com.hmall.api.dto.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.Collections;

/** Compatibility adapter, not an independent SPU stock writer. */
@Service
public class InventoryLegacyAdjustmentService {
    private final JdbcTemplate jdbc;
    private final InventoryCommandService commands;
    public InventoryLegacyAdjustmentService(JdbcTemplate jdbc,InventoryCommandService commands) {
        this.jdbc=jdbc;this.commands=commands;
    }

    public InventoryCommandResultDTO adjust(Long merchant,String key,Long itemId,Integer target,Long revision) {
        if(merchant==null||merchant<=0||key==null||!key.matches("[A-Za-z0-9:_./-]{1,64}")
                ||itemId==null||itemId<=0||target==null||target<0||revision==null||revision<0) {
            throw new IllegalArgumentException("调整需要商家、幂等键、目标库存和原 SKU 版本");
        }
        String operationKey="legacy-adjust:"+merchant+":"+key;
        // Reconstruct the original SKU on replay even if more variants have since been added.
        var previous=jdbc.queryForList("SELECT m.sku_id FROM inventory_movement m JOIN inventory_operation o ON o.id=m.operation_id "
                + "WHERE o.operation_key=? AND o.operation_type='LEGACY_ADJUST'",operationKey);
        long skuId;
        if(!previous.isEmpty()) skuId=((Number)previous.get(0).get("sku_id")).longValue();
        else {
            var variants=jdbc.queryForList("SELECT id FROM sku WHERE spu_id=? ORDER BY id",itemId);
            if(variants.size()!=1) throw new IllegalArgumentException("SKU_REQUIRED：必须选择唯一规格，不允许猜测");
            skuId=((Number)variants.get(0).get("id")).longValue();
        }
        var line=new InventoryCommandLineDTO();line.setItemId(itemId);line.setSkuId(skuId);
        line.setNum(target);line.setOrderLineRef("adjust:"+itemId);
        var command=new InventoryCommandDTO();command.setOperationKey(operationKey);command.setOperationType("LEGACY_ADJUST");
        command.setMerchantId(merchant);command.setExpectedRevisions(Collections.singletonMap(Long.toString(skuId),revision));
        command.setLines(Collections.singletonList(line));
        // Cardinality and ownership are rechecked after the command holds the parent lock.
        return commands.execute(command);
    }
}
