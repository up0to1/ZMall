package com.hmall.item.inventory;

import com.hmall.api.dto.InventoryCommandDTO;
import com.hmall.api.dto.InventoryCommandLineDTO;
import com.hmall.api.dto.InventoryCommandResultDTO;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.Collections;

@Service
public class InventorySkuStatusService {
    private final JdbcTemplate jdbc;
    private final InventoryCommandService commands;

    public InventorySkuStatusService(JdbcTemplate jdbc,InventoryCommandService commands) {
        this.jdbc=jdbc;this.commands=commands;
    }

    public InventoryCommandResultDTO changeStatus(Long merchant,String key,Long skuId,Integer target,Long revision) {
        if(merchant==null||merchant<=0||key==null||!key.matches("[A-Za-z0-9:_./-]{1,64}")
                ||skuId==null||skuId<=0||target==null||(target!=0&&target!=1)||revision==null||revision<0) {
            throw new IllegalArgumentException("规格启停需要商家、幂等键、SKU、0/1状态和非负版本");
        }
        var rows=jdbc.queryForList("SELECT spu_id FROM sku WHERE id=?",skuId);
        if(rows.isEmpty()) throw new IllegalArgumentException("SKU 不存在");
        var line=new InventoryCommandLineDTO();line.setSkuId(skuId);
        line.setItemId(((Number)rows.get(0).get("spu_id")).longValue());line.setNum(target);
        line.setOrderLineRef("status:"+skuId);
        var command=new InventoryCommandDTO();command.setOperationKey("status:"+merchant+":"+key);
        command.setMerchantId(merchant);command.setOperationType("SET_STATUS");
        command.setExpectedRevisions(Collections.singletonMap(skuId.toString(),revision));
        command.setLines(Collections.singletonList(line));
        // The command locks and revalidates parent ownership/SKU membership. The lookup is not authorization.
        return commands.execute(command);
    }
}
