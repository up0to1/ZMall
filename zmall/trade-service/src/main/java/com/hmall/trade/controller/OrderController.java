package com.hmall.trade.controller;

import com.hmall.api.vo.MerchantOrderVO;
import com.hmall.common.domain.PageDTO;
import com.hmall.api.dto.ItemDeletedMessage;
import com.hmall.api.dto.OrderStatsDTO;
import com.hmall.api.dto.ProfitStatsDTO;
import com.hmall.api.dto.ProfitTrendDTO;
import com.hmall.api.dto.SalesTrendDTO;
import com.hmall.api.dto.TopItemDTO;
import com.hmall.common.exception.UnauthorizedException;
import com.hmall.common.utils.UserContext;
import com.hmall.trade.domain.dto.OrderFormDTO;
import com.hmall.trade.domain.dto.ShipOrderDTO;
import com.hmall.trade.domain.po.Order;
import com.hmall.trade.service.IOrderService;
import com.hmall.trade.service.CheckoutService;
import com.hmall.trade.service.CheckoutException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import io.swagger.annotations.ApiParam;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@Api(tags = "订单管理接口")
@RestController
@RequestMapping("/orders")
@RequiredArgsConstructor
public class OrderController {

    private final IOrderService orderService;
    @Autowired(required=false)
    private CheckoutService checkout;
    @Autowired
    private com.hmall.trade.service.CheckoutRequestStore buyerRequests;

    @GetMapping("/internal/buyer-checkout/{reference}")
    public java.util.Map<String,Object> buyerCheckoutStatus(@PathVariable("reference") String reference) {
        Long buyer=UserContext.getUser();
        if(buyer==null || buyer<=0) throw new UnauthorizedException("需要买家登录");
        Long orderId=buyerRequests.committedBuyerOrder(buyer,reference);
        MerchantOrderVO order=orderService.queryOrderById(orderId);
        return java.util.Map.of("order_id",orderId.toString(),"status",order.getStatus(),
                "status_text",order.getStatusText(),"payable_minor",order.getTotalFee());
    }
    @Autowired
    private com.hmall.trade.service.BuyerQuoteProof buyerQuotes;

    @PostMapping("/buyer-confirm")
    public Long confirmBuyerPreview(@RequestBody OrderFormDTO form) {
        String key = buyerQuotes.requestKey(form.getBuyerQuoteProof());
        if (checkout == null)
            throw new CheckoutException(503,"CHECKOUT_UNAVAILABLE","买家结算尚未启用");
        return checkout.submit(form,key);
    }

    @PostMapping("/buyer-preview")
    public org.springframework.http.ResponseEntity<?> previewBuyerOrder(@RequestBody OrderFormDTO form) {
        return org.springframework.http.ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                .body(orderService.previewBuyerOrder(form));
    }

    @ApiOperation("创建商品订单")
    @PostMapping
    public Long createOrder(@RequestBody OrderFormDTO orderFormDTO,
                            @RequestHeader(value="Idempotency-Key",required=false) String requestKey) {
        if (orderFormDTO.getBuyerQuoteProof() != null) return confirmBuyerPreview(orderFormDTO);
        if(checkout==null)throw new CheckoutException(503,"CHECKOUT_UNCONFIRMED","新下单流程未就绪，请稍后重试");
        return checkout.submit(orderFormDTO, requestKey);
    }

    @ApiOperation("查询订单详情")
    @GetMapping("/{id}")
    public MerchantOrderVO queryOrderById(@PathVariable("id") Long orderId) {
        return orderService.queryOrderById(orderId);
    }

    @Autowired
    private com.hmall.trade.mapper.OrderMapper evidenceOrders;

    @GetMapping("/internal/{id}/balance-evidence")
    public MerchantOrderVO balanceOrderEvidence(@PathVariable("id") Long orderId) {
        Order order = evidenceOrders.selectById(orderId);
        if (order == null) return null;
        return new MerchantOrderVO().setId(order.getId()).setUserId(order.getUserId())
                .setTotalFee(order.getTotalFee()).setStatus(order.getStatus());
    }

    @ApiOperation("模拟支付成功")
    @PutMapping("/internal/{id}/pay")
    public void markOrderPaySuccess(@PathVariable("id") Long orderId) {
        orderService.markOrderPaySuccess(orderId);
    }

    @ApiOperation("取消订单")
    @PutMapping("/{id}/cancel")
    public void cancelOrder(@PathVariable("id") Long orderId) {
        if (UserContext.getUser() == null || UserContext.getUser() <= 0) {
            throw new UnauthorizedException("请先登录");
        }
        orderService.cancelOrder(orderId);
    }

    @ApiOperation("用户申请退款（待发货，直接成功）")
    @PutMapping("/{id}/refund")
    public void applyRefund(@PathVariable("id") Long orderId) {
        orderService.applyRefund(orderId);
    }

    @ApiOperation("用户申请退货（已到货，需商家审核）")
    @PutMapping("/{id}/return")
    public void applyReturn(@PathVariable("id") Long orderId) {
        orderService.applyReturn(orderId);
    }

    @ApiOperation("用户取消退货（审核前可取消）")
    @PutMapping("/{id}/cancel-return")
    public void cancelReturn(@PathVariable("id") Long orderId) {
        orderService.cancelReturn(orderId);
    }

    @ApiOperation("用户确认收货")
    @PutMapping("/{id}/confirm")
    public void confirmReceive(@PathVariable("id") Long orderId) {
        orderService.confirmReceive(orderId);
    }

    @ApiOperation("用户评价订单后更新状态")
    @PutMapping("/{id}/comment")
    public void commentOrder(@PathVariable("id") Long orderId) {
        orderService.commentOrder(orderId);
    }

    @ApiOperation("用户删除订单（逻辑删除，进回收站）")
    @DeleteMapping("/{id}")
    public void deleteOrder(@PathVariable("id") Long orderId) {
        orderService.deleteOrder(orderId);
    }

    @ApiOperation("用户批量删除订单")
    @DeleteMapping("/batch")
    public int batchDeleteOrders(@RequestBody List<Long> orderIds) {
        return orderService.batchDeleteOrders(orderIds);
    }

    @ApiOperation("用户从回收站恢复订单")
    @PutMapping("/{id}/restore")
    public void restoreOrder(@PathVariable("id") Long orderId) {
        orderService.restoreOrder(orderId);
    }

    @ApiOperation("前台-用户订单列表")
    @GetMapping("/user/page")
    public PageDTO<MerchantOrderVO> queryUserOrderPage(
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "10") int size,
            @RequestParam(value = "status", required = false) Integer status,
            @RequestParam(required = false) Long orderId,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate from,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate through) {
        Long userId = UserContext.getUser();
        return orderService.queryUserOrderPage(userId, page, size, status, orderId, from, through);
    }

    @ApiOperation("前台-用户回收站订单列表")
    @GetMapping("/user/trash")
    public PageDTO<MerchantOrderVO> queryTrashOrderPage(
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "10") int size) {
        Long userId = UserContext.getUser();
        return orderService.queryTrashOrderPage(userId, page, size);
    }

    @ApiOperation("商家后台-订单分页查询")
    @GetMapping("/merchant/page")
    public PageDTO<MerchantOrderVO> queryMerchantOrderPage(
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "10") int size,
            @RequestParam(value = "status", required = false) Integer status,
            @RequestParam(value = "beginTime", required = false) String beginTime,
            @RequestParam(value = "endTime", required = false) String endTime,
            @RequestParam(value = "orderId", required = false) String orderId) {
        return orderService.queryMerchantOrderPage(page, size, status, beginTime, endTime, orderId);
    }

    @ApiOperation("商家后台-订单详情")
    @GetMapping("/merchant/{id}")
    public MerchantOrderVO queryMerchantOrderDetail(@PathVariable("id") Long orderId) {
        return orderService.queryMerchantOrderDetail(orderId);
    }

    @ApiOperation("商家后台-发货（可填写物流公司/单号；不填则模拟发货直接到货）")
    @PutMapping("/merchant/{id}/ship")
    public void shipOrder(@PathVariable("id") Long orderId,
                          @RequestBody(required = false) ShipOrderDTO shipDTO) {
        orderService.shipOrder(orderId, shipDTO);
    }

    @ApiOperation("商家后台-退款（同意退货，立刻退钱）")
    @PutMapping("/merchant/{id}/refund")
    public void refundOrder(@PathVariable("id") Long orderId) {
        orderService.refundOrder(orderId);
    }

    @ApiOperation("商家后台-审核通过退货")
    @PutMapping("/merchant/{id}/approve-return")
    public void approveReturn(@PathVariable("id") Long orderId) {
        orderService.approveReturn(orderId);
    }

    @ApiOperation("商家后台-拒绝退货")
    @PutMapping("/merchant/{id}/reject-return")
    public void rejectReturn(@PathVariable("id") Long orderId) {
        orderService.rejectReturn(orderId);
    }

    @ApiOperation("商家后台-订单统计")
    @GetMapping("/merchant/stats")
    public OrderStatsDTO getMerchantOrderStats() {
        return orderService.getMerchantOrderStats();
    }

    @ApiOperation("商家后台-销售趋势")
    @GetMapping("/merchant/sales-trend")
    public List<SalesTrendDTO> getSalesTrend(
            @RequestParam(value = "days", defaultValue = "7") Integer days) {
        return orderService.getSalesTrend(days);
    }

    @ApiOperation("商家后台-热销商品")
    @GetMapping("/merchant/top-items")
    public List<TopItemDTO> getTopItems(
            @RequestParam(value = "limit", defaultValue = "10") Integer limit) {
        return orderService.getTopItems(limit);
    }

    @ApiOperation("商家后台-利润统计（含销售额/成本/运费/折扣/毛利/净利/利润率）")
    @GetMapping("/merchant/profit-stats")
    public ProfitStatsDTO getProfitStats(
            @RequestParam(value = "days", required = false) Integer days) {
        return orderService.getProfitStats(days);
    }

    @ApiOperation("商家后台-利润趋势（按天，含销售额/成本/运费/净利）")
    @GetMapping("/merchant/profit-trend")
    public List<ProfitTrendDTO> getProfitTrend(
            @RequestParam(value = "days", defaultValue = "7") Integer days) {
        return orderService.getProfitTrend(days);
    }

    @ApiOperation("查询用户已完成订单中的 item_id 去重列表（用于排除已购买的商品）")
    @GetMapping("/user/item-ids")
    public List<Long> queryUserOrderItemIds(
            @ApiParam("可选当前用户ID；若提供必须与登录身份一致")
            @RequestParam(value = "userId", required = false) Long userId) {
        Long currentUserId = UserContext.getUser();
        if (currentUserId == null || currentUserId <= 0) {
            throw new UnauthorizedException("请先登录");
        }
        if (userId != null && !userId.equals(currentUserId)) {
            throw new UnauthorizedException("无权查询其他用户的购买记录");
        }
        return orderService.queryUserOrderItemIds(currentUserId);
    }

    /** Internal recommendation helper. The gateway blocks this path from external callers. */
    @GetMapping("/internal/user/item-ids")
    public List<Long> queryUserOrderItemIdsInternal(@RequestParam("userId") Long userId) {
        if (userId == null || userId <= 0) {
            throw new IllegalArgumentException("用户ID无效");
        }
        return orderService.queryUserOrderItemIds(userId);
    }

    /**
     * 内部接口：商品被物理删除时，标记所有引用该商品的 order_detail 快照
     * <p>路径 /orders/internal/** 已在网关层禁止外部访问，仅供微服务间通过 FeignClient 调用。
     */
    @PostMapping("/internal/item-deleted")
    public void markItemDeletedInOrders(@RequestBody ItemDeletedMessage msg) {
        if (msg == null || msg.getItemId() == null) {
            return;
        }
        orderService.markItemDeletedInOrders(msg.getItemId(), msg.getItemName());
    }
}
