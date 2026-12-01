package com.hmall.trade.service;

import com.hmall.common.exception.BadRequestException;
import com.hmall.trade.domain.po.Order;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Holds returned legacy units by SPU without publishing an unverified SKU quantity. */
@Service
@RequiredArgsConstructor
public class LegacyStockReleaseService {
    private final JdbcTemplate jdbc;

    @Transactional(propagation = Propagation.MANDATORY)
    public void release(Order order, Long packageId, Long merchantId) {
        if (order.usesSkuInventory() || (order.getOrderType() != null && order.getOrderType() != 1)) {
            throw new IllegalArgumentException("仅旧库存模式的普通订单可登记商品库存");
        }
        holdLines(order,packageId,merchantId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void holdUnverifiedPackage(Order order, Long packageId, long merchantId) {
        if(!order.usesSkuInventory() || packageId==null || merchantId<=0) throw new IllegalArgumentException("缺少规格订单包裹归属");
        holdPackage(order,packageId,merchantId);
    }

    private void holdPackage(Order order, long packageId, long merchantId) {
        jdbc.update("INSERT INTO `hm-social`.merchant_governance_audit(actor_id,merchant_id,action,reason) VALUES(?,?,?,?)",
                com.hmall.common.utils.UserContext.getUser(),merchantId,"SKU_REFUND_HOLD","package:"+packageId+":order:"+order.getId());
    }

    private void holdLines(Order order, Long packageId, Long merchantId) {
        if ((packageId == null) != (merchantId == null)) throw new IllegalArgumentException("缺少包裹归属");

        // Use the same parent lock as checkout cancellation and package refunds.
        jdbc.queryForObject("SELECT id FROM `order` WHERE id=? FOR UPDATE", Long.class, order.getId());
        String selection = "SELECT id,item_id,merchant_id,num FROM order_detail WHERE order_id=?"
                + (merchantId == null ? "" : " AND merchant_id=?") + " ORDER BY id";
        Object[] params = merchantId == null ? new Object[]{order.getId()} : new Object[]{order.getId(), merchantId};
        List<ReleasedLine> lines = jdbc.query(selection, (row, index) -> new ReleasedLine(
                row.getLong("id"), row.getLong("item_id"), row.getObject("merchant_id", Long.class), row.getInt("num")), params);
        if (lines.isEmpty() || lines.stream().anyMatch(line -> line.getItemId() <= 0 || line.getQuantity() <= 0)) {
            if(packageId!=null){
                holdPackage(order,packageId,merchantId);
                return;
            }
            throw new BadRequestException("旧订单缺少可核验的商品或数量，无法登记库存");
        }
        for (ReleasedLine line : lines) {
            var previous = jdbc.queryForList("SELECT order_detail_id FROM legacy_stock_release WHERE order_detail_id=?",
                    Long.class, line.getDetailId());
            if (!previous.isEmpty()) continue;
            jdbc.update("INSERT INTO legacy_stock_release (order_id,order_detail_id,item_id,merchant_id,quantity,package_id) "
                            + "VALUES (?,?,?,?,?,?)", order.getId(), line.getDetailId(), line.getItemId(), line.getMerchantId(),
                    line.getQuantity(), packageId);
        }
    }

    @lombok.Value
    private static class ReleasedLine {
        long detailId;
        long itemId;
        Long merchantId;
        int quantity;
    }
}
