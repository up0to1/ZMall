package com.hmall.item.inventory;

import com.hmall.api.dto.InventoryCommandDTO;
import com.hmall.api.dto.InventoryCommandLineDTO;
import com.hmall.api.dto.InventoryCommandResultDTO;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.List;
import java.util.Map;

@Service
public class InventoryReceiptService {
    private final JdbcTemplate jdbc;
    private final InventoryCommandService commands;

    public InventoryReceiptService(JdbcTemplate jdbc, InventoryCommandService commands) {
        this.jdbc = jdbc; this.commands = commands;
    }

    public InventoryCommandResultDTO receive(Long merchantId, String receiptKey, Long skuId, Integer quantity) {
        if (merchantId == null || merchantId <= 0 || receiptKey == null || !receiptKey.matches("[A-Za-z0-9:_./-]{1,64}")
                || skuId == null || skuId <= 0 || quantity == null || quantity <= 0) {
            throw new IllegalArgumentException("入库需要商家、幂等键、SKU 和正整数数量");
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT spu_id FROM sku WHERE id = ?", skuId);
        if (rows.isEmpty()) throw new IllegalArgumentException("SKU 不存在");
        InventoryCommandLineDTO line = new InventoryCommandLineDTO();
        line.setItemId(((Number) rows.get(0).get("spu_id")).longValue());
        line.setSkuId(skuId); line.setNum(quantity); line.setOrderLineRef("receipt:" + skuId);
        InventoryCommandDTO command = new InventoryCommandDTO();
        command.setOperationKey("receive:" + merchantId + ":" + receiptKey);
        command.setOperationType("RECEIVE"); command.setMerchantId(merchantId);
        command.setLines(Collections.singletonList(line));
        return commands.execute(command);
    }
}
