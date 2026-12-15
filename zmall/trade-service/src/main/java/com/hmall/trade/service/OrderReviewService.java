package com.hmall.trade.service;

import com.hmall.api.client.SocialClient;
import com.hmall.api.dto.CommentCreateDTO;
import com.hmall.api.dto.ReviewLineDTO;
import com.hmall.api.dto.ReviewReceiptDTO;
import com.hmall.api.dto.VerifiedReviewDTO;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.exception.BizIllegalException;
import com.hmall.common.utils.UserContext;
import com.hmall.trade.domain.po.Order;
import com.hmall.trade.domain.po.OrderDetail;
import com.hmall.trade.mapper.OrderMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.stream.Collectors;

/** Review writes and fulfillment mutations serialize on the same durable parent-order lock. */
@Service
@RequiredArgsConstructor
public class OrderReviewService {
    private final JdbcTemplate jdbc;
    private final OrderMapper orders;
    private final IOrderDetailService details;
    private final SocialClient social;

    @Transactional(rollbackFor = Exception.class)
    public List<ReviewLineDTO> lines(Long orderId) {
        Snapshot snapshot = snapshot(orderId);
        reconcile(snapshot);
        return snapshot.lines.stream().map(line -> {
            ReviewLineDTO view = new ReviewLineDTO();
            view.setId(line.getId());
            view.setItemId(line.getItemId());
            view.setSkuId(line.getSkuId());
            view.setName(line.getName());
            view.setImage(deletedSnapshot(line) ? null : line.getImage());
            view.setNum(line.getNum());
            view.setCanFollowUp(snapshot.followUpTargets.contains(line.getId()));
            view.setState(snapshot.reviewed.contains(line.getId()) ? "REVIEWED"
                    : snapshot.eligible.contains(line.getId()) ? "AVAILABLE" : "UNAVAILABLE");
            return view;
        }).collect(Collectors.toList());
    }

    @Transactional(rollbackFor = Exception.class)
    public void submit(CommentCreateDTO input) {
        if (input == null || input.getOrderId() == null || input.getOrderDetailId() == null) {
            throw new BadRequestException("请选择真实订单明细");
        }
        Snapshot snapshot = snapshot(input.getOrderId());
        OrderDetail line = snapshot.lines.stream()
                .filter(row -> Objects.equals(row.getId(), input.getOrderDetailId())).findFirst()
                .orElseThrow(() -> new BadRequestException("订单明细不存在"));
        if (!Objects.equals(line.getItemId(), input.getItemId()) || !Objects.equals(line.getSkuId(), input.getSkuId())) {
            throw new BadRequestException("评价商品或规格不一致");
        }
        if (!snapshot.eligible.contains(line.getId())) throw new BadRequestException("该订单明细暂不符合评价条件");
        // Historical reviews have no line ID. A unique historical item match is treated as reviewed.
        if (snapshot.reviewed.contains(line.getId()) && !snapshot.verified.contains(line.getId())) {
            reconcile(snapshot);
            return;
        }
        VerifiedReviewDTO verified = new VerifiedReviewDTO();
        verified.setOrderId(snapshot.order.getId());
        verified.setOrderDetailId(line.getId());
        verified.setItemId(line.getItemId());
        verified.setSkuId(line.getSkuId());
        verified.setMerchantId(line.getMerchantId());
        verified.setItemName(line.getName());
        verified.setRating(input.getRating());
        verified.setContent(input.getContent());
        verified.setImages(input.getImages());
        // The remote commit precedes the order projection. A lost response or projection failure
        // is recovered by an identical retry or the buyer's next review-state read.
        social.saveVerifiedReview(verified);
        snapshot.reviewed.add(line.getId());
        reconcile(snapshot);
    }

    @Transactional(rollbackFor = Exception.class)
    public void complete(Long orderId) {
        Snapshot snapshot = snapshot(orderId);
        if (!reconcile(snapshot)) throw new BadRequestException("请先完成全部符合条件的商品评价");
    }

    private Snapshot snapshot(Long orderId) {
        Long buyer = UserContext.getUser();
        if (buyer == null || buyer <= 0 || orderId == null || orderId <= 0) throw new BizIllegalException("订单不存在或不可操作");
        // Lock only matching owner rows, then read the order under that lock.
        if (jdbc.queryForList("SELECT id FROM `order` WHERE id=? AND user_id=? AND user_deleted=0 FOR UPDATE",
                Long.class, orderId, buyer).isEmpty()) throw new BizIllegalException("订单不存在或不可操作");
        Order order = orders.selectById(orderId);
        if (order == null || !buyer.equals(order.getUserId())) throw new BizIllegalException("订单不存在或不可操作");
        if (Integer.valueOf(2).equals(order.getOrderType())) return new Snapshot(order, List.of(), Set.of(), new HashSet<>(), Set.of());
        List<OrderDetail> lines = details.lambdaQuery().eq(OrderDetail::getOrderId, orderId).list();
        Map<Long, Boolean> packages = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT merchant_id,status,paid_amount,refunded_amount FROM order_store_package WHERE order_id=?", orderId)) {
            Long merchant = ((Number) row.get("merchant_id")).longValue();
            long paid = ((Number) row.get("paid_amount")).longValue();
            long refunded = ((Number) row.get("refunded_amount")).longValue();
            packages.put(merchant, received(((Number) row.get("status")).intValue())
                    && !(paid > 0 && refunded >= paid));
        }
        Set<Long> eligible = lines.stream().filter(line -> eligible(order, line, packages))
                .map(OrderDetail::getId).collect(Collectors.toSet());
        List<ReviewReceiptDTO> receipts = social.orderReviews(orderId);
        if (receipts == null) throw new IllegalStateException("评价状态暂不可用");
        Map<Long, Long> itemByLine = lines.stream().filter(line -> line.getId() != null && line.getItemId() != null)
                .collect(Collectors.toMap(OrderDetail::getId, OrderDetail::getItemId));
        Set<Long> verified = receipts.stream().filter(receipt -> receipt.getOrderDetailId() != null
                        && Objects.equals(itemByLine.get(receipt.getOrderDetailId()), receipt.getItemId()))
                .map(ReviewReceiptDTO::getOrderDetailId).collect(Collectors.toSet());
        Set<Long> reviewed = new HashSet<>(verified);
        Map<Long, List<OrderDetail>> byItem = lines.stream().filter(line -> line.getItemId() != null)
                .collect(Collectors.groupingBy(OrderDetail::getItemId));
        for (ReviewReceiptDTO receipt : receipts) {
            List<OrderDetail> candidates = byItem.getOrDefault(receipt.getItemId(), List.of());
            if (receipt.getOrderDetailId() == null && candidates.size() == 1) reviewed.add(candidates.get(0).getId());
        }
        Snapshot snapshot = new Snapshot(order, lines, eligible, reviewed, verified);
        receipts.stream().filter(ReviewReceiptDTO::isCanFollowUp).map(ReviewReceiptDTO::getOrderDetailId)
                .filter(verified::contains).forEach(snapshot.followUpTargets::add);
        return snapshot;
    }

    static boolean eligible(Order order, OrderDetail line, Map<Long, Boolean> packages) {
        if (order.getPayTime() == null || order.getCloseTime() != null || order.getStatus() == null
                || !Set.of(2, 3, 4, 6, 7, 8).contains(order.getStatus())
                || (order.getOrderType() != null && !Set.of(1, 3).contains(order.getOrderType()))
                || line.getId() == null || line.getItemId() == null || line.getMerchantId() == null
                || line.getMerchantId() <= 0 || line.getNum() == null || line.getNum() <= 0) return false;
        if (packages.isEmpty()) return received(order.getStatus()) && order.getEndTime() != null;
        return Boolean.TRUE.equals(packages.get(line.getMerchantId()));
    }

    private static boolean deletedSnapshot(OrderDetail line) {
        return (line.getName() != null && line.getName().strip().endsWith("】商品已删除"))
                || (line.getImage() != null && line.getImage().matches("(?i).*/items/deleted\\.jpg(?:[?#].*)?"));
    }

    private static boolean received(int status) { return status == 4 || status == 6; }

    private boolean reconcile(Snapshot snapshot) {
        // Only a terminal fulfilled parent can become reviewed; other packages may still be in flight.
        if (snapshot.order.getStatus() == null || !received(snapshot.order.getStatus()) || snapshot.eligible.isEmpty()) return false;
        if (!snapshot.reviewed.containsAll(snapshot.eligible)) {
            // Older clients marked the parent complete after reviewing only one item.
            if (snapshot.order.getStatus() == 6) jdbc.update("UPDATE `order` SET status=4 WHERE id=? AND status=6", snapshot.order.getId());
            return false;
        }
        if (snapshot.order.getStatus() == 4) {
            jdbc.update("UPDATE `order` SET status=6,comment_time=COALESCE(comment_time,NOW()) WHERE id=? AND status=4",
                    snapshot.order.getId());
        }
        return true;
    }

    private static final class Snapshot {
        final Order order;
        final List<OrderDetail> lines;
        final Set<Long> eligible;
        final Set<Long> reviewed;
        final Set<Long> verified;
        final Set<Long> followUpTargets = new HashSet<>();
        Snapshot(Order order, List<OrderDetail> lines, Set<Long> eligible, Set<Long> reviewed, Set<Long> verified) {
            this.order = order;
            this.lines = lines;
            this.eligible = eligible;
            this.reviewed = reviewed;
            this.verified = verified;
        }
    }
}
