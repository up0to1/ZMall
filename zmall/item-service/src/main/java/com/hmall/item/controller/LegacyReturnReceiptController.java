package com.hmall.item.controller;

import com.hmall.api.dto.InventoryCommandDTO;
import com.hmall.api.dto.InventoryCommandLineDTO;
import com.hmall.api.dto.InventoryCommandResultDTO;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.common.utils.UserContext;
import com.hmall.item.inventory.InventoryCommandService;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.Map;

@RestController
@RequiredArgsConstructor
@RequestMapping("/items/admin/legacy-returns")
public class LegacyReturnReceiptController {
    private final JdbcTemplate jdbc;
    private final InventoryCommandService inventory;
    private static final String RELEASES = "`hm-trade`.legacy_stock_release";
    private static final String RECEIVED = "(SELECT COALESCE(SUM(m.delta),0) FROM inventory_movement m "
            + "JOIN inventory_operation op ON op.id=m.operation_id WHERE m.order_line_ref=CONCAT('legacy-return:',r.id) "
            + "AND op.operation_type='RECEIVE' AND op.reason_code='LEGACY_RETURN_RECEIPT' AND op.status='SUCCEEDED')";

    @Data public static class Batch {
        private Long skuId;
        private Integer quantity;
        private Integer previouslyReceived;
    }

    private long merchant() {
        Long actor=UserContext.getUser();
        if(actor==null || actor<=0) throw new ForbiddenException("需要商家登录");
        return actor;
    }

    private static final String AUDIT = "`hm-social`.merchant_governance_audit";
    private static final String OPEN = "NOT EXISTS (SELECT 1 FROM "+AUDIT+" a WHERE a.action='LEGACY_NO_RESTOCK' "
            +"AND a.reason LIKE CONCAT(r.id,':%'))";

    @Data public static class Explanation { private String reason; }

    private String reason(Explanation form) {
        String value=form==null || form.getReason()==null ? "" : form.getReason().trim();
        if(value.isEmpty() || value.length()>400) throw new BadRequestException("请填写不超过400字的原因");
        return value;
    }

    private void requireAdmin(Integer role) {
        if(role==null || role!=com.hmall.common.enums.UserRole.PLATFORM_ADMIN) throw new ForbiddenException("需要本平台管理员权限");
        long actor=merchant();
        if(jdbc.queryForList("SELECT id FROM `hm-user`.`user` WHERE id=? AND role=? AND status=1 FOR SHARE",
                Long.class,actor,com.hmall.common.enums.UserRole.PLATFORM_ADMIN).size()!=1)
            throw new ForbiddenException("当前账号不是有效的平台管理员");
    }

    private static final String PACKAGES = "`hm-trade`.order_store_package";
    private static final String PACKAGE_CASE = " FROM "+PACKAGES+" p JOIN "+AUDIT+" h ON h.action='SKU_REFUND_HOLD' "
            +"AND h.merchant_id=p.merchant_id AND h.reason=CONCAT('package:',p.id,':order:',p.order_id) "
            +"WHERE NOT EXISTS (SELECT 1 FROM "+AUDIT+" c WHERE c.action='SKU_REFUND_CLOSED' AND c.reason LIKE CONCAT('package:',p.id,':%')) ";

    private List<Map<String,Object>> packages(long after, Long owner) {
        String sql="SELECT p.id,p.order_id,p.merchant_id, (SELECT n.reason FROM "+AUDIT+" n WHERE n.action='SKU_REFUND_NOTE' "
                +"AND n.actor_id=p.merchant_id AND n.merchant_id=p.merchant_id AND n.reason LIKE CONCAT('package:',p.id,':%') "
                +"ORDER BY n.id DESC LIMIT 1) AS merchant_note "+PACKAGE_CASE+"AND p.id>? "
                +(owner==null?"":"AND p.merchant_id=? ")+"ORDER BY p.id LIMIT 50";
        return owner==null?jdbc.queryForList(sql,after):jdbc.queryForList(sql,after,owner);
    }

    @GetMapping("/packages")
    public List<Map<String,Object>> heldPackages(@RequestParam(defaultValue="0") long after) {
        return packages(after,merchant());
    }

    @GetMapping("/platform/packages")
    public List<Map<String,Object>> reviewPackages(@RequestHeader(value="user-role",required=false) Integer role,
                                                   @RequestParam(defaultValue="0") long after) {
        requireAdmin(role);
        return packages(after,null);
    }

    @PostMapping("/packages/{id}/explanation")
    @Transactional
    public void explainPackage(@PathVariable long id,@RequestBody Explanation form) {
        recordPackage(id,merchant(),reason(form));
    }

    @PostMapping("/platform/packages/{id}/close")
    @Transactional
    public void closePackage(@PathVariable long id,@RequestBody Explanation form,@RequestHeader(value="user-role",required=false) Integer role) {
        requireAdmin(role);
        recordPackage(id,null,reason(form));
    }

    private void recordPackage(long id,Long owner,String explanation) {
        String lock="SELECT merchant_id FROM "+PACKAGES+" WHERE id=? AND status=5";
        List<Long> owners=owner==null?jdbc.queryForList(lock+" FOR UPDATE",Long.class,id)
                :jdbc.queryForList(lock+" AND merchant_id=? FOR UPDATE",Long.class,id,owner);
        if(owners.size()!=1) throw new BadRequestException("未找到可处理的已退款包裹");
        long merchantId=owners.get(0);
        if(jdbc.queryForList("SELECT p.id "+PACKAGE_CASE+"AND p.id=?",Long.class,id).size()!=1)
            throw new BadRequestException("该包裹不在待核对状态");
        String prefix="package:"+id+":";
        if(owner==null && jdbc.queryForList("SELECT id FROM "+AUDIT+" WHERE action='SKU_REFUND_NOTE' AND actor_id=? "
                +"AND merchant_id=? AND reason LIKE ? ORDER BY id DESC LIMIT 1 FOR SHARE",Long.class,merchantId,merchantId,prefix+"%").isEmpty())
            throw new BadRequestException("需要本店先为本包裹提交说明");
        jdbc.update("INSERT INTO "+AUDIT+"(actor_id,merchant_id,action,reason) VALUES(?,?,?,?)",merchant(),merchantId,
                owner==null?"SKU_REFUND_CLOSED":"SKU_REFUND_NOTE",prefix+explanation);
    }

    @GetMapping("/platform/pending")
    public List<Map<String,Object>> review(@RequestHeader(value="user-role",required=false) Integer role,
                                            @RequestParam(defaultValue="0") long after) {
        requireAdmin(role);
        return jdbc.queryForList("SELECT r.*, "+RECEIVED+" AS received, (SELECT a.reason FROM "+AUDIT+" a "
                +"WHERE a.action='LEGACY_RETURN_NOTE' AND a.reason LIKE CONCAT(r.id,':%') ORDER BY a.id DESC LIMIT 1) AS merchant_note "
                +"FROM "+RELEASES+" r WHERE r.id>? AND "+OPEN+" HAVING received<quantity ORDER BY r.id LIMIT 50",after);
    }

    @PostMapping("/{id}/explanation")
    @Transactional
    public void explain(@PathVariable long id,@RequestBody Explanation form) {
        long owner=merchant();
        var rows=jdbc.queryForList("SELECT id FROM "+RELEASES+" WHERE id=? AND merchant_id=? FOR UPDATE",Long.class,id,owner);
        if(rows.isEmpty()) throw new BadRequestException("未找到本店记录");
        audit(id,owner,"LEGACY_RETURN_NOTE",reason(form));
    }

    @PostMapping("/platform/{id}/close")
    @Transactional
    public void close(@PathVariable long id,@RequestBody Explanation form,@RequestHeader(value="user-role",required=false) Integer role) {
        requireAdmin(role);
        var rows=jdbc.queryForList("SELECT merchant_id,quantity FROM "+RELEASES+" WHERE id=? FOR UPDATE",id);
        if(rows.size()!=1) throw new BadRequestException("记录不存在");
        var row=rows.get(0);
        long received=jdbc.queryForObject("SELECT "+RECEIVED+" FROM "+RELEASES+" r WHERE r.id=?",Long.class,id);
        long remaining=((Number)row.get("quantity")).longValue()-received;
        if(remaining<=0) throw new BadRequestException("已全部入库");
        if(row.get("merchant_id")==null) throw new BadRequestException("无法核验商家归属");
        long owner=((Number)row.get("merchant_id")).longValue();
        if(jdbc.queryForList("SELECT id FROM "+AUDIT+" WHERE action='LEGACY_RETURN_NOTE' AND actor_id=? AND merchant_id=? "
                +"AND reason LIKE ? ORDER BY id DESC LIMIT 1 FOR SHARE",Long.class,owner,owner,id+":%").isEmpty())
            throw new BadRequestException("需要本店先为本条记录提交说明");
        audit(id,owner,"LEGACY_NO_RESTOCK","不回补 "+remaining+" 件；"+reason(form));
    }

    private void ensureOpen(long id) {
        if(!jdbc.queryForList("SELECT id FROM "+AUDIT+" WHERE action='LEGACY_NO_RESTOCK' AND reason LIKE ? LIMIT 1 FOR UPDATE",
                Long.class,id+":%").isEmpty()) throw new BadRequestException("已无回补结案");
    }

    private void audit(long id,long owner,String action,String note) {
        ensureOpen(id);
        jdbc.update("INSERT INTO "+AUDIT+"(actor_id,merchant_id,action,reason) VALUES(?,?,?,?)",merchant(),owner,action,id+":"+note);
    }

    @GetMapping
    public List<Map<String,Object>> pending(@RequestParam(defaultValue="0") long after) {
        return jdbc.queryForList("SELECT r.id,r.order_id,r.item_id,r.quantity,"+RECEIVED+" AS received "
                +"FROM "+RELEASES+" r WHERE r.merchant_id=? AND r.id>? AND "+OPEN+" HAVING received<quantity ORDER BY r.id LIMIT 50",merchant(),after);
    }

    @GetMapping("/{id}/skus")
    public List<Map<String,Object>> skus(@PathVariable long id) {
        return jdbc.queryForList("SELECT s.id,s.name,s.sku_code FROM "+RELEASES+" r JOIN item i ON i.id=r.item_id AND i.creater=r.merchant_id "
                +"JOIN sku s ON s.spu_id=i.id WHERE r.merchant_id=? AND r.id=? AND i.status IN(1,2) AND i.item_type=1 "
                +"AND NOT EXISTS (SELECT 1 FROM `hm-trade`.`order` o WHERE o.id=r.order_id AND o.inventory_mode='SKU') "
                +"AND s.status IN(0,1) ORDER BY s.id",merchant(),id);
    }

    @PostMapping("/{id}/receipt")
    @Transactional
    public InventoryCommandResultDTO receive(@PathVariable long id,@RequestBody Batch batch) {
        long actor=merchant();
        if(batch.getSkuId()==null || batch.getQuantity()==null || batch.getQuantity()<=0 ||
                batch.getPreviouslyReceived()==null || batch.getPreviouslyReceived()<0) throw new BadRequestException("请核实规格和实收数量");
        var state=jdbc.queryForList("SELECT state FROM `hm-social`.shop_governance WHERE merchant_id=? FOR SHARE",String.class,actor);
        if(state.size()!=1 || !List.of("ACTIVE","FROZEN").contains(state.get(0))) throw new ForbiddenException("店铺不可登记历史收货");
        var rows=jdbc.queryForList("SELECT r.item_id,r.quantity,r.order_detail_id FROM "+RELEASES+" r JOIN `hm-trade`.`order` o ON o.id=r.order_id "
                +"WHERE r.id=? AND r.merchant_id=? AND (o.inventory_mode='LEGACY' OR o.inventory_mode IS NULL) FOR UPDATE",id,actor);
        if(rows.size()!=1) throw new BadRequestException("未找到本店历史退回记录");
        var release=rows.get(0);
        int before=batch.getPreviouslyReceived();
        String key="LEGACY_RETURN:"+id+":"+before;
        boolean replay=!jdbc.queryForList("SELECT id FROM inventory_operation WHERE operation_key=? AND operation_type='RECEIVE' FOR UPDATE",Long.class,key).isEmpty();
        if(!replay) {
            ensureOpen(id);
            long received=jdbc.queryForObject("SELECT "+RECEIVED+" FROM "+RELEASES+" r WHERE r.id=?",Long.class,id);
            if(before!=received || received+batch.getQuantity()>((Number)release.get("quantity")).longValue())
                throw new BadRequestException("剩余数量已变化，请刷新后重新核对");
        }
        var command=new InventoryCommandDTO();
        command.setOperationKey(key);
        command.setOperationType("RECEIVE");
        command.setRequestOrigin("ZMALL_UI");
        command.setActorUserId(actor);
        command.setMerchantId(actor);
        command.setReasonCode("LEGACY_RETURN_RECEIPT");
        var line=new InventoryCommandLineDTO();
        line.setItemId(((Number)release.get("item_id")).longValue());
        line.setOrderLineRef("legacy-return:"+id);
        line.setSkuId(batch.getSkuId());
        line.setNum(batch.getQuantity());
        command.setLines(List.of(line));
        var result=inventory.execute(command);
        if(!replay) jdbc.update("INSERT INTO `hm-social`.merchant_governance_audit(actor_id,merchant_id,action,reason) VALUES(?,?,'LEGACY_RETURN_RECEIPT',?)",
                actor,actor,"订单明细 "+release.get("order_detail_id")+"，SKU "+batch.getSkuId()+"，实收 "+batch.getQuantity()+"，入库键 "+key);
        return result;
    }
}
