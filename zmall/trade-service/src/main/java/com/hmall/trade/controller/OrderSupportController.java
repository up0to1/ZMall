package com.hmall.trade.controller;

import com.hmall.common.enums.UserRole;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.common.utils.UserContext;
import com.hmall.trade.service.StorePackageService;
import com.hmall.trade.service.ComplaintService;
import com.hmall.trade.service.OperationAuditService;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/orders")
@RequiredArgsConstructor
public class OrderSupportController {
    private final StorePackageService packages;
    private final JdbcTemplate jdbc;
    private final ComplaintService complaints;
    private final OperationAuditService audit;

    @PostMapping("/{orderId}/packages/{packageId}/disputes")
    public void submit(@PathVariable Long orderId, @PathVariable Long packageId, @RequestBody DisputeBody body) {
        requireRole(UserRole.CONSUMER);
        if (body.kind == null || !Set.of("delivery", "aftersales", "complaint").contains(body.kind)) {
            throw new BadRequestException("申诉类型无效");
        }
        packages.submitDispute(orderId, packageId, body.kind, requiredText(body.description),
                body.evidence == null || body.evidence.isBlank() ? null : requiredText(body.evidence));
    }

    @PostMapping("/{orderId}/packages/{packageId}/disputes/{id}/evidence")
    public void evidence(@PathVariable Long orderId, @PathVariable Long packageId, @PathVariable Long id,
                         @RequestBody StepBody body) {
        complaints.respond(orderId, packageId, id, requireRole(UserRole.CONSUMER), false,
                body.revision, requiredText(body.note));
    }

    @PostMapping("/merchant/{orderId}/packages/{packageId}/disputes/{id}/reply")
    public void reply(@PathVariable Long orderId, @PathVariable Long packageId, @PathVariable Long id,
                      @RequestBody StepBody body) {
        complaints.respond(orderId, packageId, id, requireRole(UserRole.MERCHANT_ADMIN), true,
                body.revision, requiredText(body.note));
    }

    @GetMapping("/admin/complaints")
    public Map<String,Object> complaints(@RequestParam(required=false) Long orderId,
                                         @RequestParam(required=false) Long merchantId,
                                         @RequestParam(required=false) String kind,
                                         @RequestParam(required=false) String phase,
                                         @RequestParam(defaultValue="1") int page) {
        requireRole(UserRole.PLATFORM_ADMIN);
        return complaints.page(orderId, merchantId, kind, phase, page);
    }

    @PostMapping("/admin/complaints/{id}/actions")
    public void handle(@PathVariable Long id, @RequestBody StepBody body) {
        complaints.handle(id, requireRole(UserRole.PLATFORM_ADMIN), body.action, body.revision, requiredText(body.note));
    }

    @GetMapping("/admin/operation-audit")
    public Map<String,Object> audit(@RequestParam(required=false) Long orderId,
                                    @RequestParam(required=false) Long merchantId,
                                    @RequestParam(required=false) Long actorId,
                                    @RequestParam(required=false) String source,
                                    @RequestParam(defaultValue="1") int page) {
        requireRole(UserRole.PLATFORM_ADMIN);
        return audit.page(orderId, merchantId, actorId, source, page);
    }

    @PostMapping("/merchant/{orderId}/packages/{packageId}/tracking")
    public void tracking(@PathVariable Long orderId, @PathVariable Long packageId, @RequestParam String status) {
        if (!Set.of("transit", "out-for-delivery", "delivered", "delivery-exception").contains(status)) {
            throw new BadRequestException("物流状态无效");
        }
        packages.track(orderId, packageId, status);
    }

    @GetMapping("/admin/support")
    public Map<String,Object> support(@RequestParam(required = false) Long orderId,
                                      @RequestParam(defaultValue = "1") int page) {
        requireRole(UserRole.PLATFORM_ADMIN);
        if (page < 1 || page > 10_000) throw new BadRequestException("页码无效");
        int offset = (page - 1) * 25;
        String filter = " WHERE (? IS NULL OR p.order_id=?)";
        var disputes = jdbc.queryForList("SELECT CAST(d.id AS CHAR) AS id,d.kind,d.description,d.evidence,d.status,d.resolution,"
                + "d.created_at AS createdAt,CAST(p.order_id AS CHAR) AS orderId,p.merchant_id AS merchantId FROM order_dispute d"
                + " JOIN order_store_package p ON p.id=d.package_id" + filter
                + " AND d.kind='delivery' AND (d.status='CLOSED' OR NOT EXISTS "
                + "(SELECT 1 FROM order_dispute_step s WHERE s.dispute_id=d.id))"
                + " ORDER BY (d.status='OPEN') DESC,d.id DESC LIMIT 25 OFFSET ?", orderId, orderId, offset);
        var events = jdbc.queryForList("SELECT e.actor_id AS actorId,e.actor_type AS actorType,e.action,"
                + "e.created_at AS createdAt,CAST(p.order_id AS CHAR) AS orderId,p.id AS packageId FROM order_package_event e"
                + " JOIN order_store_package p ON p.id=e.package_id" + filter
                + " ORDER BY e.id DESC LIMIT 25 OFFSET ?", orderId, orderId, offset);
        return Map.of("disputes", disputes, "events", events);
    }

    @PutMapping("/admin/support/{id}")
    public void resolve(@PathVariable Long id, @RequestBody DisputeBody body) {
        packages.resolveDispute(id, requireRole(UserRole.PLATFORM_ADMIN), requiredText(body.resolution));
    }

    @GetMapping("/merchant/insights")
    public Map<String,Object> insights() {
        Long merchant = requireRole(UserRole.MERCHANT_ADMIN);
        String paidPackages = " FROM order_store_package p JOIN `order` o ON o.id=p.order_id "
                + "WHERE p.merchant_id=? AND o.pay_time>=CURRENT_DATE - INTERVAL 29 DAY "
                + "AND o.user_id>0 AND p.status NOT IN (1,9)";
        Map<String,Object> result = new LinkedHashMap<>(jdbc.queryForMap(
                "SELECT COUNT(*) AS paidOrders,COUNT(DISTINCT o.user_id) AS buyers,"
                        + "COUNT(CASE WHEN p.status=5 THEN 1 END) AS refundedOrders" + paidPackages, merchant));
        com.hmall.trade.service.ShopConversionMetrics.append(jdbc, merchant, result);
        result.put("repeatBuyers", jdbc.queryForObject("SELECT COUNT(*) FROM (SELECT o.user_id" + paidPackages
                + " GROUP BY o.user_id HAVING COUNT(*)>=2) repeat_buyers", Long.class, merchant));
        result.put("skuSales", jdbc.queryForList(
                "SELECT CAST(d.sku_id AS CHAR) AS skuId,MAX(d.name) AS label,SUM(d.num) AS quantity "
                        + "FROM order_detail d JOIN `order` o ON o.id=d.order_id JOIN order_store_package p "
                        + "ON p.order_id=d.order_id AND p.merchant_id=d.merchant_id WHERE d.merchant_id=? "
                        + "AND d.sku_id IS NOT NULL AND o.pay_time>=CURRENT_DATE - INTERVAL 29 DAY "
                        + "AND p.status NOT IN (1,5,9) GROUP BY d.sku_id ORDER BY quantity DESC,d.sku_id LIMIT 20",
                merchant));
        result.putAll(jdbc.queryForMap(
                "SELECT COUNT(*) AS activeSkus,COUNT(CASE WHEN EXISTS (SELECT 1 FROM order_detail d "
                        + "JOIN `order` o ON o.id=d.order_id JOIN order_store_package p ON p.order_id=d.order_id "
                        + "AND p.merchant_id=d.merchant_id WHERE d.sku_id=s.id AND d.merchant_id=i.creater "
                        + "AND o.pay_time>=CURRENT_DATE - INTERVAL 29 DAY AND p.status NOT IN (1,5,9)) THEN 1 END) AS sellingSkus "
                        + "FROM `hm-item`.sku s JOIN `hm-item`.item i ON i.id=s.spu_id "
                        + "WHERE i.creater=? AND i.status=1 AND s.status=1", merchant));
        return result;
    }

    private Long requireRole(int role) {
        Long actor = UserContext.getUser();
        if (actor == null || actor <= 0 || jdbc.queryForList(
                "SELECT id FROM `hm-user`.`user` WHERE id=? AND role=? AND status=1",
                Long.class, actor, role).size() != 1) {
            throw new ForbiddenException("权限不足");
        }
        return actor;
    }

    private String requiredText(String text) {
        if (text == null || text.isBlank() || text.length() > 500) {
            throw new BadRequestException("请填写 1 至 500 字");
        }
        return text.trim();
    }

    @Data
    public static class StepBody {
        private String action;
        private Integer revision;
        private String note;
    }

    @Data
    public static class DisputeBody {
        private String kind;
        private String description;
        private String evidence;
        private String resolution;
    }
}
