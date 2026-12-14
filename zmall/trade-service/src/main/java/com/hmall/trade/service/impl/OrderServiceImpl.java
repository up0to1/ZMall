package com.hmall.trade.service.impl;

import com.hmall.api.client.CartClient;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import cn.hutool.json.JSONUtil;
import com.hmall.api.vo.MerchantOrderVO;
import com.hmall.common.domain.PageDTO;
import com.hmall.api.client.ItemClient;
import com.hmall.api.client.UserClient;
import com.hmall.api.client.SkuClient;
import com.hmall.api.client.PayClient;
import com.hmall.trade.service.InventoryRecoveryService;
import com.hmall.trade.service.InventoryReturnReceiptService;
import com.hmall.trade.service.MerchantOrderProfit;
import com.hmall.trade.service.OrderReturnPaymentEvidence;
import com.hmall.trade.service.SalesFactLedger;
import com.hmall.trade.service.WalletOrderRefundService;
import com.hmall.trade.service.SkuOrderAssembler;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import com.hmall.api.dto.*;
import com.hmall.common.config.RedisConstants;
import com.hmall.common.constants.MqConstants;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.exception.BizIllegalException;
import com.hmall.common.exception.CommonException;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.common.utils.CollUtils;
import com.hmall.common.utils.RabbitMqHelper;
import com.hmall.common.utils.UserContext;
import com.hmall.trade.domain.dto.OrderFormDTO;
import com.hmall.trade.domain.dto.ShipOrderDTO;
import com.hmall.trade.domain.po.*;
import com.hmall.trade.mapper.CouponMapper;
import com.hmall.trade.mapper.OrderMapper;
import com.hmall.trade.mapper.SeckillCouponMapper;
import com.hmall.trade.mapper.SeckillItemMapper;
import com.hmall.trade.mapper.UserCouponMapper;
import com.hmall.trade.service.ICouponService;
import com.hmall.trade.service.IOrderDetailService;
import com.hmall.trade.service.IOrderLogisticsService;
import com.hmall.trade.service.IOrderService;
import io.seata.spring.annotation.GlobalTransactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class OrderServiceImpl extends ServiceImpl<OrderMapper, Order> implements IOrderService {

    private final ItemClient itemClient;
    private final UserClient userClient;
    private final IOrderDetailService detailService;
    private final RabbitMqHelper rabbitMqHelper;
    private final UserCouponMapper userCouponMapper;
    private final CouponMapper couponMapper;
    private final SeckillItemMapper seckillItemMapper;
    private final SeckillCouponMapper seckillCouponMapper;
    private final ICouponService couponService;
    private final IOrderLogisticsService orderLogisticsService;
    private final StringRedisTemplate stringRedisTemplate;

    @Autowired
    private com.hmall.trade.service.StorePackageService storePackages;
    @Autowired
    private com.hmall.trade.service.OrderReviewService orderReviews;
    @Autowired
    private com.hmall.trade.service.TradeStoreOperatingGuard storeOperatingGuard;


    @Value("${zmall.seckill-order-timeout-ms:1800000}")
    private int seckillOrderTimeoutMs;
    @Autowired
    private SkuClient skuClient;
    @Autowired(required = false)
    private InventoryRecoveryService inventoryRecovery;

    @Autowired
    private com.hmall.trade.service.LegacyStockReleaseService legacyStockRelease;
    @Autowired(required = false)
    private InventoryReturnReceiptService inventoryReturns;
    @Autowired(required = false)
    private SalesFactLedger salesFactLedger;
    @Autowired
    private ObjectProvider<IOrderService> transactionalOrders;
    @Autowired
    private PayClient payClient;
    @Autowired
    private CartClient cartClient;
    @Autowired
    private WalletOrderRefundService walletOrderRefundService;
    @Autowired
    private OrderReturnPaymentEvidence returnPaymentEvidence;
    @Autowired
    private com.hmall.trade.service.BuyerQuoteProof buyerQuotes;

    private void requireBuyerForm(OrderFormDTO form) {
        if (!Integer.valueOf(3).equals(form.getPaymentType()) || form.getCouponId()!=null ||
                form.getOutfitRecordId()!=null || form.getOutfitTaskId()!=null || form.getOutfitIndex()!=null)
            throw new BadRequestException("此入口仅支持普通余额待付款订单");
    }

    @Override
    @Transactional
    public Map<String,Object> previewBuyerOrder(OrderFormDTO form) {
        Long buyer = UserContext.getUser();
        if (buyer == null || buyer <= 0) throw new ForbiddenException("需要买家登录");
        if (form == null || form.getAddressId() == null || form.getAddressId() <= 0 ||
                form.getCouponId() != null || form.getDetails() == null || form.getDetails().isEmpty() ||
                form.getDetails().size() > 100) throw new BadRequestException("仅支持本人地址与普通商品结算");
        AddressDTO address = userClient.findAddressById(form.getAddressId());
        requireBuyerForm(form);
        if (address == null || !buyer.equals(address.getUserId()) || !form.getAddressId().equals(address.getId()))
            throw new BadRequestException("收货地址不可用");
        Map<Long,Integer> quantities = new LinkedHashMap<>();
        for (OrderDetailDTO line : form.getDetails()) {
            if (line == null || line.getItemId() == null || line.getItemId() <= 0 || line.getSkuId() == null ||
                    line.getSkuId() <= 0 || line.getNum() == null || line.getNum() <= 0 || line.getNum() > 10000)
                throw new BadRequestException("请核对商品、规格和数量");
            quantities.merge(line.getItemId(), line.getNum(), Math::addExact);
        }
        List<ItemDTO> items = itemClient.queryItemByIds(quantities.keySet());
        if (items == null || items.size() != quantities.size()) throw new BadRequestException("商品不可用");
        for (ItemDTO item : items) {
            if (item == null || !quantities.containsKey(item.getId()) || Integer.valueOf(2).equals(item.getItemType()))
                throw new BadRequestException("商品不支持普通结算");
            storeOperatingGuard.requireActive(item.getCreater());
        }
        SkuOrderAssembler assembler = new SkuOrderAssembler();
        List<OrderDetail> details = assembler.prepare(form.getDetails(), items, skuClient);
        List<Map<String,Object>> lines = new ArrayList<>();
        for (OrderDetail row : details) {
            lines.add(Map.of("item_id",row.getItemId().toString(),"sku_id",row.getSkuId().toString(),
                    "quantity",row.getNum(),"unit_price_minor",row.getPrice(),"revision",row.getSkuRevision().toString()));
        }
        int amount = assembler.total(details);
        int shipping = calculateShippingFee(address,items,quantities);
        return Map.of("lines",lines,"address_id",address.getId().toString(),"currency","CNY",
                "buyer_quote_proof",buyerQuotes.issue(buyer,address,details,amount,shipping),
                "merchandise_minor",amount,"shipping_minor",shipping,
                "payable_minor",amount);
    }

    @Override
    @GlobalTransactional
    @Transactional(rollbackFor = Exception.class)
    public Long createOrder(OrderFormDTO orderFormDTO) {
        Long userId = UserContext.getUser();

        // 1.订单数据
        Order order = new Order();
        // 1.1.查询商品
        List<OrderDetailDTO> detailDTOS = orderFormDTO.getDetails();
        // 1.2.获取商品id和数量的Map
        if (detailDTOS == null || detailDTOS.isEmpty() || detailDTOS.size() > 100
                || detailDTOS.stream().anyMatch(d -> d == null || d.getItemId() == null || d.getItemId() <= 0
                        || d.getNum() == null || d.getNum() <= 0)) {
            throw new BadRequestException("订单需要 1–100 条有效规格及正整数数量");
        }
        Map<Long, Integer> itemNumMap;
        try {
            itemNumMap = detailDTOS.stream().collect(Collectors.toMap(
                    OrderDetailDTO::getItemId, OrderDetailDTO::getNum, Math::addExact));
        } catch (ArithmeticException error) { throw new BadRequestException("订单数量超过支持范围", error); }
        Set<Long> itemIds = itemNumMap.keySet();
        // 1.3.查询商品
        List<ItemDTO> items = itemClient.queryItemByIds(itemIds);
        if (items == null || items.size() < itemIds.size()) {
            throw new BadRequestException("商品不存在");
        }
        items.forEach(item -> storeOperatingGuard.requireActive(item.getCreater()));
        // 商品计价和明细始终使用服务端校验后的规格。库存模式只决定库存写入路径。
        SkuOrderAssembler assembler = new SkuOrderAssembler();
        List<OrderDetail> details = assembler.prepare(detailDTOS, items, skuClient);
        Map<Long, Integer> productSubtotals = assembler.subtotalsByProduct(details);
        int total = assembler.total(details);

        // 2.优惠券计算
        Long couponId = orderFormDTO.getCouponId();
        CheckoutDiscount discount = couponId == null ? new CheckoutDiscount(0, Set.of())
                : calculateDiscount(couponId, userId, total, productSubtotals);
        int discountAmount = discount.amount;
        int actualFee = Math.max(0, total - discountAmount);

        order.setTotalFee(actualFee);
        order.setDiscountAmount(discountAmount);
        order.setCouponId(couponId);
        order.setPaymentType(orderFormDTO.getPaymentType());
        order.setUserId(userId);
        // 秒杀商品必须通过秒杀通道下单，不允许通过普通下单接口
        boolean hasSeckillItem = detailDTOS.stream().anyMatch(d -> {
            ItemDTO itemDTO = items.stream()
                    .filter(i -> i.getId().equals(d.getItemId()))
                    .findFirst().orElse(null);
            return itemDTO != null && itemDTO.getItemType() != null && itemDTO.getItemType() == 2;
        });
        if (hasSeckillItem) {
            throw new BadRequestException("秒杀商品请通过秒杀通道下单");
        }
        order.setOrderType(1); // 普通商品订单
        order.setInventoryMode("SKU");
        order.setStatus(1);
        // 查询收货地址（一次查询，运费计算和物流记录共用）
        com.hmall.api.dto.AddressDTO addressDTO = null;
        if (orderFormDTO.getAddressId() != null) {
            try {
                addressDTO = userClient.findAddressById(orderFormDTO.getAddressId());
            } catch (Exception e) {
                log.warn("查询收货地址失败: addressId={}", orderFormDTO.getAddressId(), e);
            }
        }
        // 计算运费：根据收货地址和商品重量估算（国内默认 800 分=8元，跨境 5000 分=50元）
        int postFee = calculateShippingFee(addressDTO, items, itemNumMap);
        if (orderFormDTO.getBuyerQuoteProof()!=null) {
            requireBuyerForm(orderFormDTO);
            buyerQuotes.verify(orderFormDTO.getBuyerQuoteProof(),userId,addressDTO,details,actualFee,postFee);
        }
        order.setPostFee(postFee);
        // 1.6.将Order写入数据库order表中
        save(order);

        // 2.5.保存物流记录（含收货地址、发货地、运费）
        saveOrderLogistics(order.getId(), addressDTO, postFee, items, itemNumMap);

        // 3.保存订单详情
        for (OrderDetail row : details) row.setOrderId(order.getId());
        detailService.saveBatch(details);
        returnPaymentEvidence.captureCheckout(order, details, discount.eligibleItems);

        // P1-6 修复：ORDER_PLACE 用户行为事件原在事务内发送，若后续 deductStock 失败回滚，
        // MQ 消息已发无法回滚。现移到 deductStock 之后，并通过 afterCommit 回调发送。
        // 详见下方 5.1 节。

        List<OrderDetailDTO> cartRows = detailDTOS.stream().filter(row -> row.getCartRowId() != null)
                .collect(Collectors.toList());
        if (!cartRows.isEmpty()) {
            cartClient.checkoutRows(cartRows);
        }

        // 5.扣减库存
        try {
            InventoryCommandDTO command = new InventoryCommandDTO();
            command.setOperationKey("order:" + order.getId()); command.setOperationType("DEDUCT");
            List<InventoryCommandLineDTO> lines = new ArrayList<>();
            Map<String,Long> quoteRevisions=new java.util.TreeMap<>();
            for (OrderDetail row : details) {
                if(row.getSkuRevision()==null||row.getSkuRevision()<0) throw new BizIllegalException("规格报价缺少版本");
                quoteRevisions.put(row.getSkuId().toString(),row.getSkuRevision());
                InventoryCommandLineDTO line = new InventoryCommandLineDTO();
                line.setOrderLineRef(order.getId() + ":" + row.getSkuId()); line.setItemId(row.getItemId());
                line.setSkuId(row.getSkuId()); line.setNum(row.getNum()); lines.add(line);
            }
            command.setLines(lines);
            command.setExpectedRevisions(quoteRevisions);
            inventoryRecovery.recordDeduction(order.getId(), command);
            InventoryCommandResultDTO result = itemClient.executeInventory(command);
            if (result == null || !"SUCCEEDED".equals(result.getStatus()) || result.getOperationId() == null) {
                throw new BizIllegalException("规格库存扣减未确认");
            }
        } catch (Exception e) {
            throw new BizIllegalException("库存扣减失败或结果未确认", e);
        }

        // 5.1 发送 ORDER_PLACE 用户行为事件到 user.behavior.exchange（Phase 2.5 个性化推荐画像）
        // P1-6 修复：优先注册 afterCommit 回调，事务提交后才发 MQ，避免事务回滚后 MQ 已发无法回滚。
        // 若无 Spring 事务上下文（@GlobalTransactional 场景，createOrder 未标注 @Transactional），
        // 降级为扣减库存后直接发送（保持原行为，但移到 deductStock 之后避免回滚后仍发 MQ）。
        // 注意：afterCommit 回调无法访问事务上下文，需提前捕获 userId、details、items（effectively final）。
        registerOrderPlaceBehavior(userId, details, items);

        // 6.标记优惠券为"已下单"
        if (couponId != null) {
            markCouponOrdered(couponId, userId, order.getId());
        }

        // 6.5 AI 随心搭联动：下单成功后标记搭配记录为"已下单"（accepted=1+action=order+orderId）
        // 仅立即下单流程携带 outfit 上下文；失败不阻塞下单主流程（搭配状态可后续对账）
        String outfitTaskId = orderFormDTO.getOutfitTaskId();
        if (orderFormDTO.getOutfitRecordId() != null || (outfitTaskId != null && !outfitTaskId.isEmpty())) {
            try {
                itemClient.markOutfitOrdered(orderFormDTO.getOutfitRecordId(),
                        outfitTaskId, orderFormDTO.getOutfitIndex(),
                        order.getId(), userId);
                log.info("搭配记录已下单标记已回调: orderId={}, outfitRecordId={}, outfitTaskId={}, outfitIndex={}",
                        order.getId(), orderFormDTO.getOutfitRecordId(), outfitTaskId, orderFormDTO.getOutfitIndex());
            } catch (Exception e) {
                log.warn("标记搭配记录已下单失败（不影响下单）: orderId={}, err={}", order.getId(), e.getMessage());
            }
        }

        // 7.发送延迟消息，用于超时未支付取消订单
        rabbitMqHelper.sendConfirmedDelay(MqConstants.DELAY_EXCHANGE_NAME,
                MqConstants.DELAY_ORDER_KEY, order.getId(), 30 * 60 * 1000);

        return order.getId();
    }

    /**
     * 发送 ORDER_PLACE 用户行为事件（P1-6 修复）
     * <p>优先注册 afterCommit 回调，事务提交后才发 MQ，避免事务回滚后 MQ 已发无法回滚。
     * 若无 Spring 事务上下文（@GlobalTransactional 场景，createOrder 未标注 @Transactional），
     * 降级为直接发送（保持原行为，但已移到 deductStock 之后避免回滚后仍发 MQ）。
     *
     * @param userId  下单用户 ID（effectively final，供 afterCommit 回调捕获）
     * @param details 订单详情列表（effectively final）
     * @param items   商品 DTO 列表（effectively final）
     */
    private void registerOrderPlaceBehavior(Long userId, List<OrderDetail> details, List<ItemDTO> items) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    doSendOrderPlaceBehavior(userId, details, items);
                }
            });
        } else {
            // 无 Spring 事务上下文（@GlobalTransactional 场景）：降级为直接发送
            doSendOrderPlaceBehavior(userId, details, items);
        }
    }

    /**
     * 实际发送 ORDER_PLACE 用户行为事件
     * <p>对每个订单详情商品发送一个事件；ItemDTO 无 shopId 字段，使用 creater（商家ID）作为 shopId。
     * <p>查询用户性别失败时 userGender 传 null 兜底（P1-8）；单条消息发送失败不阻塞其他商品埋点。
     */
    private void doSendOrderPlaceBehavior(Long userId, List<OrderDetail> details, List<ItemDTO> items) {
        Map<Long, ItemDTO> itemMap = new HashMap<>();
        for (ItemDTO i : items) {
            itemMap.put(i.getId(), i);
        }
        // 查询用户性别（失败时 userGender 传 null 兜底，P1-8；下单场景只查一次，复用到所有商品消息）
        String userGender = null;
        try {
            userGender = userClient.queryUserGender(userId);
        } catch (Exception ex) {
            log.warn("查询用户性别失败，userGender 传 null 兜底: userId={}", userId, ex);
        }
        for (OrderDetail detail : details) {
            try {
                ItemDTO itemDTO = itemMap.get(detail.getItemId());
                List<String> styleTags = null;
                if (itemDTO != null && itemDTO.getStyleTags() != null) {
                    try {
                        styleTags = JSONUtil.parseArray(itemDTO.getStyleTags()).toList(String.class);
                    } catch (Exception ignore) {
                        styleTags = null;
                    }
                }
                UserBehaviorMessage msg = new UserBehaviorMessage(
                        userId,
                        detail.getItemId(),
                        itemDTO != null ? itemDTO.getCreater() : null,
                        itemDTO != null ? itemDTO.getCategory() : null,
                        itemDTO != null ? itemDTO.getName() : null,
                        itemDTO != null ? itemDTO.getColor() : null,
                        itemDTO != null ? itemDTO.getSeason() : null,
                        itemDTO != null && itemDTO.getPrice() != null ? itemDTO.getPrice().doubleValue() : null,
                        MqConstants.BEHAVIOR_TYPE_ORDER_PLACE,
                        LocalDateTime.now().toString(),
                        itemDTO != null ? itemDTO.getImage() : null,
                        styleTags,
                        itemDTO != null ? itemDTO.getTargetGender() : null,
                        userGender
                );
                rabbitMqHelper.sendMessage(
                        MqConstants.USER_BEHAVIOR_EXCHANGE,
                        MqConstants.USER_BEHAVIOR_KEY_PREFIX + MqConstants.BEHAVIOR_TYPE_ORDER_PLACE,
                        msg
                );
                log.info("已发送用户行为事件: type={}, userId={}, itemId={}",
                        MqConstants.BEHAVIOR_TYPE_ORDER_PLACE, userId, detail.getItemId());
            } catch (Exception e) {
                log.error("发送 ORDER_PLACE 用户行为事件失败: itemId={}", detail.getItemId(), e);
            }
        }
    }

    @Override
    public MerchantOrderVO queryOrderById(Long orderId) {
        Long userId = UserContext.getUser();
        Order order = getById(orderId);
        if (order == null || !order.getUserId().equals(userId)) {
            throw new BadRequestException("订单不存在");
        }
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        MerchantOrderVO vo = new MerchantOrderVO()
                .setId(order.getId())
                .setTotalFee(order.getTotalFee())
                .setPaymentType(order.getPaymentType())
                .setUserId(order.getUserId())
                .setStatus(order.getStatus())
                .setStatusText(getStatusText(order.getStatus()))
                .setOrderType(order.getOrderType() != null ? order.getOrderType() : 1)
                .setCreateTime(order.getCreateTime() != null ? order.getCreateTime().format(formatter) : null)
                .setPayTime(order.getPayTime() != null ? order.getPayTime().format(formatter) : null)
                .setConsignTime(order.getConsignTime() != null ? order.getConsignTime().format(formatter) : null);
        if (order.getOrderType() != null && order.getOrderType() == 2) {
            vo.setItemName("优惠券购买订单");
            vo.setItemCount(1);
        } else {
            List<OrderDetail> details = detailService.lambdaQuery()
                    .eq(OrderDetail::getOrderId, orderId).list();
            if (details != null && !details.isEmpty()) {
                vo.setItemName(details.get(0).getName());
                vo.setItemCount(details.stream().mapToInt(OrderDetail::getNum).sum());
                List<MerchantOrderVO.OrderDetailVO> detailVOList = details.stream().map(d -> {
                    MerchantOrderVO.OrderDetailVO dvo = new MerchantOrderVO.OrderDetailVO();
                    dvo.setItemId(d.getItemId());
                    dvo.setSkuId(d.getSkuId());
                    dvo.setName(d.getName());
                    dvo.setPrice(d.getPrice());
                    dvo.setNum(d.getNum());
                    dvo.setImage(d.getImage());
                    return dvo;
                }).collect(Collectors.toList());
                vo.setOrderDetails(detailVOList);
            }
        }
        return attachPackages(vo, false);
    }

    /**
     * 创建优惠券购买订单
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public Long createCouponOrder(Long couponId, Long userId, Integer paymentType) {
        Coupon coupon = couponMapper.selectById(couponId);
        if (coupon == null || coupon.getPurchasePrice() == null || coupon.getPurchasePrice() <= 0) {
            throw new BadRequestException("优惠券不可购买");
        }
        storeOperatingGuard.requireActive(coupon.getCreater());
        // 校验优惠券状态和库存
        if (coupon.getStatus() != 1) {
            throw new BadRequestException("优惠券已下架");
        }
        if (coupon.getReceivedCount() >= coupon.getTotalCount()) {
            throw new BadRequestException("优惠券已领完");
        }
        // 校验用户是否已领取
        Long userReceived = Long.valueOf(userCouponMapper.selectCount((
                new LambdaQueryWrapper<UserCoupon>()
                        .eq(UserCoupon::getUserId, userId)
                        .eq(UserCoupon::getCouponId, couponId))));
        if (userReceived != null && userReceived >= coupon.getPerUserLimit()) {
            throw new BadRequestException("已达到领取上限");
        }

        Order order = new Order();
        order.setTotalFee(coupon.getPurchasePrice());
        order.setPaymentType(paymentType);
        order.setUserId(userId);
        order.setCouponId(couponId);
        order.setDiscountAmount(0);
        order.setOrderType(2); // 优惠券购买订单
        order.setStatus(1); // 未付款
        save(order);

        // 发送30分钟超时取消消息
        boolean seckillCoupon = Integer.valueOf(2).equals(coupon.getCouponType());
        try {
            rabbitMqHelper.sendDelayMessageWithConfirm(
                    MqConstants.DELAY_EXCHANGE_NAME,
                    seckillCoupon ? MqConstants.SECKILL_ORDER_TIMEOUT_KEY : MqConstants.DELAY_ORDER_KEY,
                    order.getId(),
                    seckillCoupon ? seckillOrderTimeoutMs : 30 * 60 * 1000,
                    3);
        } catch (Exception e) {
            log.error("发送优惠券购买延迟消息失败", e);
        }

        log.info("优惠券购买订单创建成功: orderId={}, couponId={}, userId={}", order.getId(), couponId, userId);
        return order.getId();
    }

    /**
     * 秒杀商品抢购成功后直接创建正式订单
     * 由SeckillOrderListener调用，不需要前端传OrderFormDTO
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public Long createSeckillOrder(Long orderId, Long userId, Long itemId, int num, int seckillPrice, Long couponId) {
        if (getById(orderId) != null) return orderId;
        // 查询商品信息
        ItemDTO item = itemClient.queryItemById(itemId);
        if (item == null) {
            throw new BadRequestException("商品不存在");
        }

        storeOperatingGuard.requireActive(item.getCreater());
        // 优惠券计算
        int discountAmount = 0;
        if (couponId != null) {
            discountAmount = calculateSeckillDiscount(couponId, userId, seckillPrice * num, itemId);
        }
        int actualFee = Math.max(0, seckillPrice * num - discountAmount);

        // 创建订单（使用秒杀价）
        Order order = new Order();
        order.setId(orderId); // 使用秒杀时生成的orderId
        order.setTotalFee(actualFee);
        order.setPaymentType(3); // 默认支付方式
        order.setUserId(userId);
        order.setOrderType(3); // 秒杀商品订单
        order.setStatus(1); // 未付款
        order.setCouponId(couponId);
        order.setDiscountAmount(discountAmount);
        save(order);

        // 保存订单详情
        OrderDetail detail = new OrderDetail();
        detail.setName(item.getName());
        detail.setPrice(seckillPrice); // 使用秒杀价
        detail.setNum(num);
        detail.setItemId(itemId);
        detail.setImage(item.getImage());
        detail.setOrderId(orderId);
        // 成本价快照（与普通订单一致，用于利润统计）
        detail.setCostPrice(item.getCostPrice() != null ? item.getCostPrice() : 0);
        // 商家ID快照：下单时从 item.creater 拷贝，商品物理删除后仍能按商家查询订单
        detail.setMerchantId(item.getCreater());
        detailService.save(detail);

        // 秒杀订单同样创建物流记录（运费默认 0，发货时商家可补填）
        saveOrderLogistics(orderId, null, 0, Collections.singletonList(item),
                Collections.singletonMap(itemId, num));

        // 扣减DB库存（秒杀商品也需要扣减DB库存，保持Redis与DB一致）
        try {
            List<OrderDetailDTO> deductList = Collections.singletonList(
                    new OrderDetailDTO().setItemId(itemId).setNum(num));
            itemClient.deductStock(deductList);
        } catch (Exception e) {
            throw new BizIllegalException("秒杀商品库存不足！");
        }

        // 标记优惠券为"已下单"
        if (couponId != null) {
            markCouponOrdered(couponId, userId, orderId);
        }

        // 发送延迟消息，超时未支付取消订单
        try {
            rabbitMqHelper.sendDelayMessageWithConfirm(
                    MqConstants.DELAY_EXCHANGE_NAME,
                    MqConstants.SECKILL_ORDER_TIMEOUT_KEY,
                    orderId,
                    seckillOrderTimeoutMs,
                    3);
        } catch (Exception e) {
            log.error("发送秒杀订单延迟消息失败", e);
        }

        log.info("秒杀商品订单创建成功: orderId={}, itemId={}, userId={}", orderId, itemId, userId);
        return orderId;
    }

    /**
     * 计算秒杀商品优惠券优惠金额
     */
    private int calculateSeckillDiscount(Long couponId, Long userId, int totalFee, Long itemId) {
        // 查询user_coupon记录，确认用户已领取且未使用
        UserCoupon userCoupon = userCouponMapper.selectOne(
                new LambdaQueryWrapper<UserCoupon>()
                        .eq(UserCoupon::getUserId, userId)
                        .eq(UserCoupon::getCouponId, couponId)
                        .eq(UserCoupon::getStatus, 1));
        if (userCoupon == null) {
            throw new BadRequestException("优惠券不可用：未领取或已使用");
        }
        // 校验有效期
        if (userCoupon.getExpireTime() != null && LocalDateTime.now().isAfter(userCoupon.getExpireTime())) {
            userCoupon.setStatus(4); // 已过期
            userCouponMapper.updateById(userCoupon);
            throw new BadRequestException("优惠券已过期");
        }
        // 查询优惠券信息
        Coupon coupon = couponMapper.selectById(couponId);
        if (coupon == null || coupon.getStatus() != 1) {
            throw new BadRequestException("优惠券不可用");
        }
        // 校验适用范围
        if (coupon.getScopeType() != null && coupon.getScopeType() == 2) {
            List<Long> scopeItemIds = couponService.getCouponItemIds(couponId);
            if (!scopeItemIds.contains(itemId)) {
                throw new BadRequestException("优惠券不适用于当前商品");
            }
        }
        // 校验有效期范围（仅固定有效期优惠券校验，领后N天有效的已通过userCoupon.expireTime校验）
        if (coupon.getValidDays() == null && coupon.getBeginTime() != null && coupon.getEndTime() != null) {
            LocalDateTime now = LocalDateTime.now();
            if (now.isBefore(coupon.getBeginTime()) || now.isAfter(coupon.getEndTime())) {
                throw new BadRequestException("优惠券不在有效期内");
            }
        }
        // 校验门槛
        if (totalFee < coupon.getThresholdAmount()) {
            throw new BadRequestException("未达到优惠券使用门槛");
        }
        // 计算优惠金额
        if (coupon.getType() == 1) {
            return coupon.getDiscountValue();
        } else if (coupon.getType() == 2) {
            return totalFee * (100 - coupon.getDiscountValue()) / 100;
        }
        return 0;
    }

    /**
     * 计算优惠券优惠金额（增加适用范围校验）
     */
    private static final class CheckoutDiscount {
        private final int amount;
        private final Set<Long> eligibleItems;

        private CheckoutDiscount(int amount, Set<Long> eligibleItems) {
            this.amount = amount;
            this.eligibleItems = Set.copyOf(eligibleItems);
        }
    }

    private CheckoutDiscount calculateDiscount(Long couponId, Long userId, int totalFee, Map<Long, Integer> productSubtotals) {
        // 查询user_coupon记录，确认用户已领取且未使用
        UserCoupon userCoupon = userCouponMapper.selectOne(
                new LambdaQueryWrapper<UserCoupon>()
                        .eq(UserCoupon::getUserId, userId)
                        .eq(UserCoupon::getCouponId, couponId)
                        .eq(UserCoupon::getStatus, 1));
        if (userCoupon == null) {
            throw new BadRequestException("优惠券不可用：未领取或已使用");
        }
        // 校验有效期
        if (userCoupon.getExpireTime() != null && LocalDateTime.now().isAfter(userCoupon.getExpireTime())) {
            userCoupon.setStatus(4); // 已过期
            userCouponMapper.updateById(userCoupon);
            throw new BadRequestException("优惠券已过期");
        }
        // 查询优惠券信息
        Coupon coupon = couponMapper.selectById(couponId);
        if (coupon == null || coupon.getStatus() != 1) {
            throw new BadRequestException("优惠券不可用");
        }
        // 校验适用范围 & 计算适用商品金额
        int scopeTotal = totalFee; // 默认全部商品适用
        Set<Long> eligibleItems = productSubtotals.keySet();
        if (coupon.getScopeType() != null && coupon.getScopeType() == 2) {
            // 部分商品适用：通过coupon_item关系表查询适用商品
            List<Long> scopeItemIds = couponService.getCouponItemIds(couponId);
            Set<Long> scopeItemIdSet = new HashSet<>(scopeItemIds);
            Set<Long> eligibleScope = productSubtotals.keySet().stream().filter(scopeItemIdSet::contains)
                    .collect(Collectors.toSet());
            if (eligibleScope.isEmpty()) {
                throw new BadRequestException("优惠券不适用于当前商品");
            }
            // 只计算适用范围内商品的金额作为门槛
            scopeTotal = productSubtotals.entrySet().stream()
                    .filter(item -> eligibleScope.contains(item.getKey()))
                    .mapToInt(Map.Entry::getValue)
                    .sum();
            if (scopeTotal < coupon.getThresholdAmount()) {
                throw new BadRequestException("适用商品未达到优惠券使用门槛");
            }
            eligibleItems = eligibleScope;
        } else {
            // 全部商品适用
            if (totalFee < coupon.getThresholdAmount()) {
                throw new BadRequestException("未达到优惠券使用门槛");
            }
        }
        // 校验有效期范围（仅固定有效期优惠券校验，领后N天有效的已通过userCoupon.expireTime校验）
        log.info("【优惠券有效期校验-多商品】couponId={} validDays={} beginTime={} endTime={}",
                coupon.getId(), coupon.getValidDays(), coupon.getBeginTime(), coupon.getEndTime());
        if (coupon.getValidDays() == null && coupon.getBeginTime() != null && coupon.getEndTime() != null) {
            LocalDateTime now = LocalDateTime.now();
            log.info("【优惠券有效期校验-多商品】now={} isBefore={} isAfter={}", now,
                    now.isBefore(coupon.getBeginTime()), now.isAfter(coupon.getEndTime()));
            if (now.isBefore(coupon.getBeginTime()) || now.isAfter(coupon.getEndTime())) {
                throw new BadRequestException("优惠券不在有效期内");
            }
        }
        // 计算优惠金额
        if (coupon.getType() == 1) {
            // 满减券：直接减免
            return new CheckoutDiscount(coupon.getDiscountValue(), eligibleItems);
        } else if (coupon.getType() == 2) {
            // 折扣券：按折扣率计算，基于适用范围内商品金额
            int discount = Math.toIntExact((long) scopeTotal * (100 - coupon.getDiscountValue()) / 100);
            return new CheckoutDiscount(discount, eligibleItems);
        }
        return new CheckoutDiscount(0, eligibleItems);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void markOrderPaySuccess(Long orderId) {
        Order order = getById(orderId);
        if (order == null) {
            log.debug("订单不存在: orderId={}", orderId);
            return;
        }

        // 优惠券购买订单：支付成功后自动发货
        if (order.getOrderType() != null && order.getOrderType() == 2) {
            boolean success = lambdaUpdate()
                    .set(Order::getStatus, 4) // 直接交易成功（自动发货）
                    .set(Order::getPayTime, LocalDateTime.now())
                    .set(Order::getConsignTime, LocalDateTime.now())
                    .set(Order::getEndTime, LocalDateTime.now())
                    .eq(Order::getId, orderId)
                    .eq(Order::getStatus, 1)
                    .update();
            if (success) {
                // 自动发货：创建user_coupon
                couponService.deliverCouponOrder(orderId, order.getUserId(), order.getCouponId());
                log.info("优惠券购买订单支付成功，自动发货: orderId={}", orderId);
            }
            return;
        }

        // 秒杀商品订单：支付成功
        if (order.getOrderType() != null && order.getOrderType() == 3) {
            boolean success = lambdaUpdate()
                    .set(Order::getStatus, 2)
                    .set(Order::getPayTime, LocalDateTime.now())
                    .eq(Order::getId, orderId)
                    .eq(Order::getStatus, 1)
                    .update();
            if (success) {
                log.info("秒杀商品订单支付成功: orderId={}", orderId);
            }
            return;
        }

        // 商品订单：使用乐观锁原子更新
        boolean success = lambdaUpdate()
                .set(Order::getStatus, 2)
                .set(Order::getPayTime, LocalDateTime.now())
                .eq(Order::getId, orderId)
                .eq(Order::getStatus, 1)
                .update();
        if (!success) {
            log.debug("订单支付状态更新跳过，订单可能已处理: orderId={}", orderId);
            return;
        }

        if (order.usesSkuInventory() && salesFactLedger != null) salesFactLedger.recordPayment(orderId);

        // 支付成功后，更新优惠券状态为"已支付"
        if (order.getCouponId() != null) {
            markCouponPaid(order.getCouponId(), order.getUserId(), order.getId());
        }
    }

    /**
     * 计算运费（单位：分）
     * <p>简化规则：首重1kg内 800分（8元），每增加1kg加 200分（2元）；跨境统一 5000分（50元）
     * <p>地址为 null 时默认 800 分
     */
    private int calculateShippingFee(com.hmall.api.dto.AddressDTO addr, List<ItemDTO> items, Map<Long, Integer> numMap) {
        if (addr == null) {
            return 800; // 默认运费 8 元
        }
        // 计算总重量（克）
        int totalWeight = 0;
        for (ItemDTO item : items) {
            int w = item.getWeight() != null ? item.getWeight() : 0;
            totalWeight += w * numMap.getOrDefault(item.getId(), 1);
        }
        // 国内运费：首重1kg 8元，续重每1kg 2元；跨境运费：50元
        // 简化：地址含"海外"/"国际"字样视为跨境，否则国内
        boolean isOverseas = addr.getProvince() != null && (addr.getProvince().contains("海外") || addr.getProvince().contains("国际"));
        if (isOverseas) {
            return 5000;
        }
        int baseFee = 800; // 首重 8 元
        if (totalWeight > 1000) {
            int extraKg = (int) Math.ceil((totalWeight - 1000) / 1000.0);
            baseFee += extraKg * 200;
        }
        return baseFee;
    }

    /**
     * 保存物流记录（含收货地址快照、运费、包裹重量）
     * <p>注意：order_logistics 表的 contact/mobile/province/city/town/street 为 NOT NULL，
     * 地址查不到时填充空字符串占位，避免 SQL 约束异常。
     */
    private void saveOrderLogistics(Long orderId, com.hmall.api.dto.AddressDTO addr, int shippingFee,
                                     List<ItemDTO> items, Map<Long, Integer> numMap) {
        OrderLogistics logistics = new OrderLogistics();
        logistics.setOrderId(orderId);
        logistics.setLogisticsType(1); // 默认国内快递
        logistics.setShippingFee(shippingFee);
        logistics.setLogisticsNumber("");
        logistics.setLogisticsCompany("");

        // 填充收货地址快照（NOT NULL 字段必须有值，地址缺失时用空串占位）
        if (addr != null) {
            logistics.setContact(addr.getContact() != null ? addr.getContact() : "");
            logistics.setMobile(addr.getMobile() != null ? addr.getMobile() : "");
            logistics.setProvince(addr.getProvince() != null ? addr.getProvince() : "");
            logistics.setCity(addr.getCity() != null ? addr.getCity() : "");
            logistics.setTown(addr.getTown() != null ? addr.getTown() : "");
            logistics.setStreet(addr.getStreet() != null ? addr.getStreet() : "");
        } else {
            // 地址为空时填充占位值，避免 NOT NULL 约束异常
            logistics.setContact("");
            logistics.setMobile("");
            logistics.setProvince("");
            logistics.setCity("");
            logistics.setTown("");
            logistics.setStreet("");
        }

        // 计算包裹总重量
        int totalWeight = 0;
        for (ItemDTO item : items) {
            int w = item.getWeight() != null ? item.getWeight() : 0;
            totalWeight += w * numMap.getOrDefault(item.getId(), 1);
        }
        logistics.setWeight(totalWeight);

        orderLogisticsService.save(logistics);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void cancelOrder(Long orderId) {
        if (storePackages != null) storePackages.rejectPackageCancellation(orderId);
        Order order = getById(orderId);
        if (order == null) {
            return;
        }
        Long currentUserId = UserContext.getUser();
        if (currentUserId != null && !currentUserId.equals(order.getUserId())) {
            throw new BizIllegalException("无权取消其他用户订单");
        }

        // 优惠券购买订单取消
        if (order.getOrderType() != null && order.getOrderType() == 2) {
            boolean success = lambdaUpdate()
                    .set(Order::getStatus, 5)
                    .set(Order::getCloseTime, LocalDateTime.now())
                    .eq(Order::getId, orderId)
                    .eq(Order::getStatus, 1)
                    .update();
            if (success) {
                // 回退秒杀券Redis库存（如果是秒杀券购买订单）
                if (order.getCouponId() != null) {
                    Coupon coupon = couponMapper.selectById(order.getCouponId());
                    if (coupon != null && coupon.getCouponType() != null && coupon.getCouponType() == 2) {
                        String stockKey = RedisConstants.SECKILL_COUPON_STOCK_KEY + order.getCouponId();
                        // 1. DB: sold_stock - 1（原子操作，先扣再读）
                        seckillCouponMapper.update(null,
                                new LambdaUpdateWrapper<SeckillCoupon>()
                                        .eq(SeckillCoupon::getCouponId, order.getCouponId())
                                        .setSql("sold_stock = GREATEST(0, sold_stock - 1)"));
                        // 2. 重新读取DB计算剩余库存并同步Redis（避免 increment 超过 seckill_stock 上限）
                        SeckillCoupon seckillCoupon = seckillCouponMapper.selectById(order.getCouponId());
                        if (seckillCoupon != null && seckillCoupon.getRushEndTime() != null
                                && seckillCoupon.getRushEndTime().isAfter(LocalDateTime.now())) {
                            int dbStock = seckillCoupon.getSeckillStock() != null ? seckillCoupon.getSeckillStock() : 0;
                            int soldStock = seckillCoupon.getSoldStock() != null ? seckillCoupon.getSoldStock() : 0;
                            int remaining = Math.max(0, dbStock - soldStock);
                            long ttl = Duration.between(LocalDateTime.now(), seckillCoupon.getRushEndTime()).getSeconds();
                            if (ttl > 0) {
                                stringRedisTemplate.opsForValue().set(stockKey, String.valueOf(remaining), ttl, TimeUnit.SECONDS);
                            }
                        }
                        // 3. 恢复用户已领数量
                        String userCountKey = RedisConstants.SECKILL_COUPON_USER_COUNT_KEY
                                + order.getCouponId() + ":" + order.getUserId();
                        stringRedisTemplate.opsForValue().decrement(userCountKey);
                        // 4. 移除订单集合中的用户
                        String orderKey = RedisConstants.SECKILL_COUPON_ORDER_KEY + order.getCouponId();
                        stringRedisTemplate.opsForSet().remove(orderKey, order.getUserId().toString());
                        log.info("秒杀券购买订单取消，已回退DB已售和Redis库存: couponId={}, userId={}",
                                order.getCouponId(), order.getUserId());
                    }
                }
                log.info("优惠券购买订单取消成功: orderId={}", orderId);
            }
            return;
        }

        // 秒杀商品订单取消
        if (order.getOrderType() != null && order.getOrderType() == 3) {
            boolean success = lambdaUpdate()
                    .set(Order::getStatus, 5)
                    .set(Order::getCloseTime, LocalDateTime.now())
                    .eq(Order::getId, orderId)
                    .eq(Order::getStatus, 1)
                    .update();
            if (success) {
                // 回退秒杀商品Redis库存
                List<OrderDetail> seckillDetails = detailService.lambdaQuery()
                        .eq(OrderDetail::getOrderId, orderId)
                        .list();
                for (OrderDetail detail : seckillDetails) {
                    String stockKey = RedisConstants.SECKILL_STOCK_KEY + detail.getItemId();
                    // 1. DB: sold_stock - 1（原子操作，先扣再读）
                    seckillItemMapper.update(null,
                            new LambdaUpdateWrapper<SeckillItem>()
                                    .eq(SeckillItem::getItemId, detail.getItemId())
                                    .setSql("sold_stock = GREATEST(0, sold_stock - 1)"));
                    // 2. 重新读取DB计算剩余库存并同步Redis（避免 increment 超过 seckill_stock 上限）
                    SeckillItem seckillItem = seckillItemMapper.selectById(detail.getItemId());
                    if (seckillItem != null && seckillItem.getRushEndTime() != null
                            && seckillItem.getRushEndTime().isAfter(LocalDateTime.now())) {
                        int dbStock = seckillItem.getSeckillStock() != null ? seckillItem.getSeckillStock() : 0;
                        int soldStock = seckillItem.getSoldStock() != null ? seckillItem.getSoldStock() : 0;
                        int remaining = Math.max(0, dbStock - soldStock);
                        long ttl = Duration.between(LocalDateTime.now(), seckillItem.getRushEndTime()).getSeconds();
                        if (ttl > 0) {
                            stringRedisTemplate.opsForValue().set(stockKey, String.valueOf(remaining), ttl, TimeUnit.SECONDS);
                        }
                    }
                    // 3. 恢复用户已购数量
                    String userCountKey = RedisConstants.SECKILL_USER_COUNT_KEY
                            + detail.getItemId() + ":" + order.getUserId();
                    stringRedisTemplate.opsForValue().decrement(userCountKey);
                    // 4. 移除订单集合中的用户
                    String orderKey = RedisConstants.SECKILL_ORDER_KEY + detail.getItemId();
                    stringRedisTemplate.opsForSet().remove(orderKey, order.getUserId().toString());
                    log.info("秒杀商品订单取消，已回退DB已售和Redis库存: itemId={}, userId={}",
                            detail.getItemId(), order.getUserId());
                }
                // 恢复DB库存
                List<OrderDetailDTO> detailDTOS = seckillDetails.stream()
                        .map(d -> new OrderDetailDTO()
                                .setItemId(d.getItemId())
                                .setNum(d.getNum()))
                        .collect(Collectors.toList());
                try {
                    itemClient.restoreStock(detailDTOS);
                } catch (Exception e) {
                    log.error("秒杀商品订单取消恢复DB库存失败，订单id：{}", orderId, e);
                }
                // 取消时恢复优惠券状态（含秒杀券Redis库存回退）
                if (order.getCouponId() != null) {
                    revertCouponToUnused(order.getCouponId(), order.getUserId(), order.getId());
                }
                log.info("秒杀商品订单取消成功: orderId={}", orderId);
            }
            return;
        }

        // 商品订单取消
        boolean success = lambdaUpdate()
                .set(Order::getStatus, 5)
                .set(Order::getCloseTime, LocalDateTime.now())
                .eq(Order::getId, orderId)
                .eq(Order::getStatus, 1)
                .update();
        if (!success) {
            log.debug("订单取消跳过，订单状态已变更: orderId={}", orderId);
            return;
        }
        if (order.usesSkuInventory()) inventoryRecovery.enqueue(orderId, "UNPAID_CANCEL");
        else legacyStockRelease.release(order, null, null);
        // AI 随心搭联动：回退搭配记录"已下单"状态（恢复下单前状态，失败不阻塞取消主流程）
        try {
            itemClient.revertOutfitOrder(orderId, order.getUserId());
            log.info("搭配记录已下单状态回退已回调: orderId={}", orderId);
        } catch (Exception e) {
            log.warn("回退搭配记录已下单状态失败（不影响取消）: orderId={}, err={}", orderId, e.getMessage());
        }

        // 取消订单时，恢复优惠券状态（含秒杀券Redis库存回退）
        if (order.getCouponId() != null) {
            revertCouponToUnused(order.getCouponId(), order.getUserId(), order.getId());
        }
    }

    /**
     * 商家订单所有权校验
     * <p>商品订单（orderType=1或3）：订单详情中必须包含当前商家的商品。
     * <p>优惠券购买订单（orderType=2）：订单关联的优惠券 creater 必须为当前商家。
     * <p>订单不存在时直接放行，交给上层方法处理。
     */
    private void checkMerchantOrderOwnership(Long orderId) {
        if (orderId == null) {
            return;
        }
        Long merchantId = UserContext.getUser();
        if (merchantId == null) {
            throw new BizIllegalException("需要商家身份");

        }
        Order order = getById(orderId);
        if (order == null) {
            return; // 订单不存在交给上层处理
        }
        // 优惠券购买订单：校验优惠券 creater
        if (order.getOrderType() != null && order.getOrderType() == 2) {
            if (order.getCouponId() == null) {
                throw new BizIllegalException("无权操作他人订单");
            }
            Coupon coupon = couponMapper.selectById(order.getCouponId());
            if (coupon == null || coupon.getCreater() == null
                    || !coupon.getCreater().equals(merchantId)) {
                throw new BizIllegalException("无权操作他人订单");
            }
            return;
        }
        // 商品订单（普通/秒杀）：校验 order_detail 中是否包含商家的商品（按 merchant_id 快照校验）
        Long count = Long.valueOf(detailService.lambdaQuery()
                .eq(OrderDetail::getOrderId, orderId)
                .eq(OrderDetail::getMerchantId, merchantId)
                .count());
        if (count == null || count == 0) {
            throw new BizIllegalException("无权操作他人订单");
        }
        if (order.getOrderType()==null || order.getOrderType()==1) {
            long total = detailService.lambdaQuery().eq(OrderDetail::getOrderId,orderId).count();
            if (count != total) throw new BizIllegalException("跨商家订单需拆分处理，不能操作其他商家订单行");
        }
    }

    private void checkMerchantRefundOwnership(Order order) {
        Long merchantId = UserContext.getUser();
        if (merchantId == null) {
            throw new BizIllegalException("需要商家身份");
        }
        if (Integer.valueOf(2).equals(order.getOrderType())) {
            checkMerchantOrderOwnership(order.getId());
            return;
        }
        List<OrderDetail> details = detailService.lambdaQuery()
                .select(OrderDetail::getMerchantId)
                .eq(OrderDetail::getOrderId, order.getId()).list();
        if (details.isEmpty() || details.stream().anyMatch(detail -> !merchantId.equals(detail.getMerchantId()))) {
            throw new BizIllegalException("整单退款或退货只能由拥有全部订单明细的商家处理");
        }
    }

    @Override
    public PageDTO<MerchantOrderVO> queryMerchantOrderPage(int page, int size, Integer status,
                                                          String beginTime, String endTime, String orderId) {
        Long merchantId = UserContext.getUser();
        if (merchantId == null) {
            return PageDTO.empty(0L, 0L);
        }
        LambdaQueryWrapper<Order> wrapper = new LambdaQueryWrapper<Order>()
                .and(scope -> scope
                        .apply("(order_type IS NULL OR order_type <> 2) AND EXISTS "
                                + "(SELECT 1 FROM order_detail d WHERE d.order_id = `order`.id AND d.merchant_id = {0})", merchantId)
                        .or()
                        .apply("order_type = 2 AND EXISTS "
                                + "(SELECT 1 FROM coupon c WHERE c.id = `order`.coupon_id AND c.creater = {0})", merchantId))
                .eq(status != null, Order::getStatus, status)
                .ge(beginTime != null && !beginTime.isEmpty(), Order::getCreateTime, beginTime)
                .le(endTime != null && !endTime.isEmpty(), Order::getCreateTime, endTime)
                .apply(orderId != null && !orderId.isBlank(), "LOCATE({0}, id) > 0", orderId)
                .orderByDesc(Order::getCreateTime, Order::getId);
        Page<Order> orderPage = page(new Page<>(page, size), wrapper);
        List<Long> itemOrderIds = orderPage.getRecords().stream()
                .filter(order -> !Integer.valueOf(2).equals(order.getOrderType()))
                .map(Order::getId).collect(Collectors.toList());
        Map<Long, List<OrderDetail>> detailsByOrder = itemOrderIds.isEmpty() ? Collections.emptyMap() :
                detailService.lambdaQuery()
                        .eq(OrderDetail::getMerchantId, merchantId)
                        .in(OrderDetail::getOrderId, itemOrderIds)
                        .orderByAsc(OrderDetail::getId)
                        .list().stream().collect(Collectors.groupingBy(OrderDetail::getOrderId));
        List<Long> pendingShipIds = orderPage.getRecords().stream()
                .filter(order -> Integer.valueOf(2).equals(order.getStatus()) && !Integer.valueOf(2).equals(order.getOrderType()))
                .map(Order::getId).collect(Collectors.toList());
        Set<Long> crossShopOrders = pendingShipIds.isEmpty() ? Collections.emptySet() :
                detailService.lambdaQuery().select(OrderDetail::getOrderId)
                        .in(OrderDetail::getOrderId, pendingShipIds)
                        .and(scope -> scope.ne(OrderDetail::getMerchantId, merchantId).or().isNull(OrderDetail::getMerchantId))
                        .list().stream().map(OrderDetail::getOrderId).collect(Collectors.toSet());

        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        List<MerchantOrderVO> list = orderPage.getRecords().stream().map(order -> {
            MerchantOrderVO vo = new MerchantOrderVO()
                    .setId(order.getId())
                    .setTotalFee(order.getTotalFee())
                    .setPaymentType(order.getPaymentType())
                    .setUserId(order.getUserId())
                    .setStatus(order.getStatus())
                    .setStatusText(getStatusText(order.getStatus()))
                    .setOrderType(order.getOrderType() != null ? order.getOrderType() : 1)
                    .setCrossShopOrder(crossShopOrders.contains(order.getId()))
                    .setCreateTime(order.getCreateTime() != null ? order.getCreateTime().format(formatter) : null)
                    .setPayTime(order.getPayTime() != null ? order.getPayTime().format(formatter) : null)
                    .setConsignTime(order.getConsignTime() != null ? order.getConsignTime().format(formatter) : null);
            if (Integer.valueOf(2).equals(order.getOrderType())) {
                vo.setItemName("优惠券购买订单");
                vo.setItemCount(1);
            } else {
                List<OrderDetail> details = detailsByOrder.getOrDefault(order.getId(), Collections.emptyList());
                boolean seckill = Integer.valueOf(3).equals(order.getOrderType());
                if (!details.isEmpty()) {
                    vo.setItemName((seckill ? "[秒杀] " : "") + details.get(0).getName());
                    vo.setItemCount(details.stream().mapToInt(OrderDetail::getNum).sum());
                } else if (seckill) {
                    vo.setItemName("[秒杀] 秒杀商品订单");
                    vo.setItemCount(1);
                }
            }
            return attachPackages(vo, true);
        }).collect(Collectors.toList());
        return PageDTO.of(orderPage.getTotal(), orderPage.getPages(), list);
    }

    @Override
    public MerchantOrderVO queryMerchantOrderDetail(Long orderId) {
        Long merchantId = UserContext.getUser();
        if (merchantId == null) {
            throw new ForbiddenException("缺少商家身份");
        }
        Order order = getById(orderId);
        if (order == null) {
            return null;
        }
        boolean couponPurchase = Integer.valueOf(2).equals(order.getOrderType());
        List<OrderDetail> details = Collections.emptyList();
        if (couponPurchase) {
            Coupon coupon = order.getCouponId() == null ? null : couponMapper.selectById(order.getCouponId());
            if (coupon == null || !merchantId.equals(coupon.getCreater())) {
                throw new ForbiddenException("无权查看该订单");
            }
        } else {
            details = detailService.lambdaQuery()
                    .eq(OrderDetail::getOrderId, orderId)
                    .eq(OrderDetail::getMerchantId, merchantId)
                    .orderByAsc(OrderDetail::getId)
                    .list();
            if (details.isEmpty()) {
                throw new ForbiddenException("无权查看该订单");
            }
        }
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        MerchantOrderVO vo = new MerchantOrderVO()
                .setId(order.getId())
                .setTotalFee(order.getTotalFee())
                .setPostFee(order.getPostFee())
                .setPaymentType(order.getPaymentType())
                .setUserId(order.getUserId())
                .setStatus(order.getStatus())
                .setStatusText(getStatusText(order.getStatus()))
                .setOrderType(order.getOrderType() != null ? order.getOrderType() : 1)
                .setCreateTime(order.getCreateTime() != null ? order.getCreateTime().format(formatter) : null)
                .setPayTime(order.getPayTime() != null ? order.getPayTime().format(formatter) : null)
                .setConsignTime(order.getConsignTime() != null ? order.getConsignTime().format(formatter) : null)
                .setEndTime(order.getEndTime() != null ? order.getEndTime().format(formatter) : null)
                .setCloseTime(order.getCloseTime() != null ? order.getCloseTime().format(formatter) : null)
                .setCommentTime(order.getCommentTime() != null ? order.getCommentTime().format(formatter) : null);
        if (couponPurchase) {
            vo.setItemName("优惠券购买订单");
            vo.setItemCount(1);
        } else {
            String namePrefix = Integer.valueOf(3).equals(order.getOrderType()) ? "[秒杀] " : "";
            vo.setItemName(namePrefix + details.get(0).getName());
            vo.setItemCount(details.stream().mapToInt(OrderDetail::getNum).sum());
            List<MerchantOrderVO.OrderDetailVO> detailVOList = details.stream().map(d -> {
                MerchantOrderVO.OrderDetailVO dvo = new MerchantOrderVO.OrderDetailVO();
                dvo.setItemId(d.getItemId());
                dvo.setSkuId(d.getSkuId());
                dvo.setName(d.getName());
                dvo.setPrice(d.getPrice());
                dvo.setCostPrice(d.getCostPrice());
                dvo.setNum(d.getNum());
                dvo.setImage(d.getImage());
                return dvo;
            }).collect(Collectors.toList());
            vo.setOrderDetails(detailVOList);
        }
        // 填充物流信息（含运费，供商家后台统计/详情查看；前台用户接口不会走到这里）
        if (order.usesSkuInventory() && order.getConsignTime() != null
                && (order.getOrderType() == null || order.getOrderType() == 1)) {
            // Receipt authorization is scoped to this merchant, even while other packages are open.
            vo.setReturnReceiptLines(inventoryReturns.preview(orderId, merchantId));
        }
        OrderLogistics logistics = orderLogisticsService.getById(orderId);
        if (logistics != null) {
            MerchantOrderVO.LogisticsVO lvo = new MerchantOrderVO.LogisticsVO();
            lvo.setLogisticsType(logistics.getLogisticsType());
            lvo.setLogisticsNumber(logistics.getLogisticsNumber());
            lvo.setLogisticsCompany(logistics.getLogisticsCompany());
            lvo.setTrackingUrl(logistics.getTrackingUrl());
            lvo.setShipFromText(logistics.getShipFromText());
            lvo.setContact(logistics.getContact());
            lvo.setMobile(logistics.getMobile());
            lvo.setProvince(logistics.getProvince());
            lvo.setCity(logistics.getCity());
            lvo.setTown(logistics.getTown());
            lvo.setStreet(logistics.getStreet());
            lvo.setWeight(logistics.getWeight());
            lvo.setShippingFee(logistics.getShippingFee());
            vo.setLogistics(lvo);
        }
        return attachPackages(vo, true);
    }

    /**
     * 发货（模拟：点击发货后商品立即变成到货状态）
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void shipOrder(Long orderId, ShipOrderDTO shipDTO) {
        if (storePackages != null && storePackages.routeLegacy(orderId, true, "ship", shipDTO)) return;
        Long merchantId = UserContext.getUser();
        if (merchantId == null) {
            throw new ForbiddenException("缺少商家身份");
        }
        Order order = getById(orderId);
        if (order == null) {
            throw new BizIllegalException("订单不存在");
        }
        if (Integer.valueOf(2).equals(order.getOrderType())) {
            checkMerchantOrderOwnership(orderId);
            throw new CommonException("优惠券购买订单无需发货", 409);
        }
        List<OrderDetail> lines = detailService.lambdaQuery().select(OrderDetail::getMerchantId)
                .eq(OrderDetail::getOrderId, orderId).list();
        if (lines.stream().noneMatch(line -> merchantId.equals(line.getMerchantId()))) {
            throw new ForbiddenException("无权发货该订单");
        }
        if (lines.stream().anyMatch(line -> !merchantId.equals(line.getMerchantId()))) {
            throw new CommonException("跨店订单暂不支持发货", 409);
        }
        boolean changed = lambdaUpdate().set(Order::getStatus, 3).set(Order::getConsignTime, LocalDateTime.now())
                .eq(Order::getId, orderId).eq(Order::getStatus, 2).isNull(Order::getConsignTime).update();
        if (!changed) throw new CommonException("订单状态不允许发货", 409);
        // 更新物流记录（物流公司/单号等），下单时已创建 order_logistics
        OrderLogistics logistics = orderLogisticsService.getById(orderId);
        if (logistics != null && shipDTO != null) {
            boolean dirty = false;
            if (shipDTO.getLogisticsCompany() != null && !shipDTO.getLogisticsCompany().isEmpty()) {
                logistics.setLogisticsCompany(shipDTO.getLogisticsCompany());
                dirty = true;
            }
            if (shipDTO.getLogisticsCompanyCode() != null && !shipDTO.getLogisticsCompanyCode().isEmpty()) {
                logistics.setLogisticsCompanyCode(shipDTO.getLogisticsCompanyCode());
                dirty = true;
            }
            if (shipDTO.getLogisticsNumber() != null && !shipDTO.getLogisticsNumber().isEmpty()) {
                logistics.setLogisticsNumber(shipDTO.getLogisticsNumber());
                dirty = true;
            }
            if (shipDTO.getTrackingUrl() != null && !shipDTO.getTrackingUrl().isEmpty()) {
                logistics.setTrackingUrl(shipDTO.getTrackingUrl());
                dirty = true;
            }
            if (dirty) {
                logistics.setUpdateTime(LocalDateTime.now());
                orderLogisticsService.updateById(logistics);
            }
        }
        log.info("订单发货成功（模拟到货）: orderId={}, 物流单号={}", orderId,
                logistics != null ? logistics.getLogisticsNumber() : null);
    }

    /**
     * 退款（商家后台操作，商品订单和优惠券订单通用）
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void refundOrder(Long orderId) {
        if (storePackages != null && storePackages.routeLegacy(orderId, true, "refund", null)) return;
        Order order = getById(orderId);
        if (order == null) {
            throw new BizIllegalException("订单不存在");
        }
        checkMerchantRefundOwnership(order);

        boolean couponPurchase = Integer.valueOf(2).equals(order.getOrderType());
        if (couponPurchase ? order.getStatus() != 4
                : order.getStatus() != 2 && order.getStatus() != 3 && order.getStatus() != 4) {
            throw new BizIllegalException("订单状态不允许退款");
        }
        closeOrderForRefund(order, false);
        refundBalance(order);

        // 优惠券购买订单退款：删除领取记录
        if (couponPurchase) {
            // 自动退款：删除user_coupon
            couponService.refundCouponOrder(orderId, order.getUserId(), order.getCouponId());
            log.info("优惠券购买订单退款成功: orderId={}", orderId);
            return;
        }

        // 秒杀商品订单退款：回退Redis库存
        if (order.getOrderType() != null && order.getOrderType() == 3) {
            // 回退秒杀商品Redis库存
            List<OrderDetail> seckillDetails = detailService.lambdaQuery()
                    .eq(OrderDetail::getOrderId, orderId).list();
            for (OrderDetail detail : seckillDetails) {
                String stockKey = RedisConstants.SECKILL_STOCK_KEY + detail.getItemId();
                stringRedisTemplate.opsForValue().increment(stockKey);
                // 恢复用户已购数量
                String userCountKey = RedisConstants.SECKILL_USER_COUNT_KEY
                        + detail.getItemId() + ":" + order.getUserId();
                stringRedisTemplate.opsForValue().decrement(userCountKey);
                // 移除订单集合中的用户
                String orderKey = RedisConstants.SECKILL_ORDER_KEY + detail.getItemId();
                stringRedisTemplate.opsForSet().remove(orderKey, order.getUserId().toString());
                log.info("秒杀商品订单退款，已回退Redis库存: itemId={}, userId={}",
                        detail.getItemId(), order.getUserId());
            }
            // 恢复DB库存
            List<OrderDetailDTO> detailDTOS = seckillDetails.stream()
                    .map(d -> new OrderDetailDTO()
                            .setItemId(d.getItemId())
                            .setNum(d.getNum()))
                    .collect(Collectors.toList());
            try {
                itemClient.restoreStock(detailDTOS);
            } catch (Exception e) {
                log.error("秒杀商品订单退款恢复DB库存失败，订单id：{}", orderId, e);
            }
            // 退款时恢复优惠券状态（含秒杀券Redis库存回退）
            if (order.getCouponId() != null) {
                revertCouponToUnused(order.getCouponId(), order.getUserId(), order.getId());
            }
            log.info("秒杀商品订单退款成功: orderId={}", orderId);
            return;
        }

        // 商品订单退款
        if (order.usesSkuInventory()) {
            boolean unshipped = order.getStatus() == 2 && order.getConsignTime() == null;
            if (unshipped) inventoryRecovery.enqueue(orderId, "UNSHIPPED_REFUND");
            else inventoryReturns.authorize(orderId,UserContext.getUser());
            // Shipped goods remain deducted until a verified physical return receipt exists.
            if (order.getCouponId() != null) revertCouponToUnused(order.getCouponId(), order.getUserId(), orderId);
            return;
        }
        legacyStockRelease.release(order, null, null);
        // 退款时恢复优惠券状态（含秒杀券Redis库存回退）
        if (order.getCouponId() != null) {
            revertCouponToUnused(order.getCouponId(), order.getUserId(), order.getId());
        }
        log.info("商品订单退款成功: orderId={}", orderId);
    }

    @Override
    public OrderStatsDTO getMerchantOrderStats() {
        Long merchantId = UserContext.getUser();
        List<Long> merchantOrderIds = findMerchantOrderIds(merchantId);
        if (merchantOrderIds.isEmpty()) {
            OrderStatsDTO empty = new OrderStatsDTO();
            empty.setTodayNew(0L); empty.setPendingShip(0L); empty.setShipped(0L);
            empty.setRefunding(0L); empty.setTodaySales(0L);
            empty.setStatusDistribution(Collections.emptyMap());
            return empty;
        }

        LocalDate today = LocalDate.now();
        List<Order> todayOrders = lambdaQuery()
                .select(Order::getId, Order::getStatus, Order::getCreateTime, Order::getTotalFee, Order::getDiscountAmount)
                .in(Order::getId, merchantOrderIds)
                .ge(Order::getCreateTime, merchantDayBoundaryUtc(today))
                .lt(Order::getCreateTime, merchantDayBoundaryUtc(today.plusDays(1)))
                .list();
        Map<Integer, Long> distribution = new TreeMap<>();
        for (Order order : todayOrders) {
            Integer status = order.getStatus();
            int key = status != null && status >= 1 && status <= 8 ? status : 0;
            distribution.merge(key, 1L, Long::sum);
        }

        OrderStatsDTO stats = new OrderStatsDTO();
        stats.setTodayNew((long) todayOrders.size());
        stats.setStatusDistribution(distribution);
        stats.setPendingShip(Long.valueOf(lambdaQuery()
                .in(Order::getId, merchantOrderIds)
                .eq(Order::getStatus, 2).eq(Order::getOrderType, 1).count()));
        stats.setShipped(Long.valueOf(lambdaQuery()
                .in(Order::getId, merchantOrderIds)
                .eq(Order::getStatus, 3).eq(Order::getOrderType, 1).count()));
        stats.setRefunding(Long.valueOf(lambdaQuery()
                .in(Order::getId, merchantOrderIds)
                .eq(Order::getStatus, 7).count()));
        stats.setTodaySales(merchantSalesByDay(merchantId, todayOrders).getOrDefault(today, 0L));
        return stats;
    }

    @Override
    public List<SalesTrendDTO> getSalesTrend(Integer days) {
        Long merchantId = UserContext.getUser();
        List<Long> merchantOrderIds = findMerchantOrderIds(merchantId);
        if (merchantOrderIds.isEmpty() || days == null || days <= 0) return Collections.emptyList();

        LocalDate today = LocalDate.now();
        LocalDate firstDay = today.minusDays(days - 1L);
        List<Order> orders = lambdaQuery()
                .in(Order::getId, merchantOrderIds)
                .ge(Order::getCreateTime, merchantDayBoundaryUtc(firstDay))
                .lt(Order::getCreateTime, merchantDayBoundaryUtc(today.plusDays(1)))
                .ne(Order::getStatus, 5)
                .list();
        Map<LocalDate, Long> orderCounts = orders.stream()
                .collect(Collectors.groupingBy(this::merchantOrderDay, Collectors.counting()));
        Map<LocalDate, Long> sales = merchantSalesByDay(merchantId, orders);
        List<SalesTrendDTO> result = new ArrayList<>();
        for (LocalDate date = firstDay; !date.isAfter(today); date = date.plusDays(1)) {
            SalesTrendDTO dto = new SalesTrendDTO();
            dto.setDate(date.toString());
            dto.setOrders(orderCounts.getOrDefault(date, 0L));
            dto.setSales(sales.getOrDefault(date, 0L));
            result.add(dto);
        }
        return result;
    }

    @Override
    public List<TopItemDTO> getTopItems(Integer limit) {
        Long merchantId = UserContext.getUser();
        List<Long> merchantOrderIds = findMerchantOrderIds(merchantId);
        if (merchantOrderIds.isEmpty() || limit == null || limit <= 0) return Collections.emptyList();
        List<Long> paidOrderIds = lambdaQuery().select(Order::getId, Order::getStatus)
                .in(Order::getId, merchantOrderIds).list().stream()
                .filter(order -> countsAsMerchantSale(order.getStatus()))
                .map(Order::getId).collect(Collectors.toList());
        if (paidOrderIds.isEmpty()) return Collections.emptyList();
        // Retain historical product snapshots after catalog deletion.
        List<OrderDetail> all = detailService.lambdaQuery()
                .eq(OrderDetail::getMerchantId, merchantId)
                .in(OrderDetail::getOrderId, paidOrderIds).list();
        Map<Long, TopItemDTO> map = new HashMap<>();
        for (OrderDetail od : all) {
            TopItemDTO dto = map.computeIfAbsent(od.getItemId(), k -> {
                TopItemDTO t = new TopItemDTO();
                t.setItemId(k);
                t.setName(od.getName());
                t.setImage(od.getImage());
                t.setSold(0);
                t.setTotalSales(0L);
                return t;
            });
            dto.setSold(dto.getSold() + od.getNum());
            dto.setTotalSales(dto.getTotalSales() + (long) od.getPrice() * od.getNum());
        }
        return map.values().stream()
                .sorted((a, b) -> b.getSold().compareTo(a.getSold()))
                .limit(limit)
                .collect(Collectors.toList());
    }

    @Override
    public ProfitStatsDTO getProfitStats(Integer days) {
        LocalDateTime startTime = days != null && days > 0
                ? LocalDate.now().minusDays(days - 1L).atStartOfDay() : null;
        List<MerchantOrderProfit> profits = findMerchantProfitOrders(startTime);
        long sales = 0;
        long cost = 0;
        long shipping = 0;
        long discount = 0;
        for (MerchantOrderProfit profit : profits) {
            sales += profit.getSales();
            cost += profit.getCost();
            shipping += profit.getShipping();
            discount += profit.getDiscount();
        }
        long grossProfit = sales - cost;
        long netProfit = grossProfit - shipping;
        double profitMargin = sales > 0 ? (double) netProfit * 100.0 / sales : 0.0;
        ProfitStatsDTO stats = new ProfitStatsDTO();
        stats.setOrderCount(profits.size());
        stats.setTotalSales(sales);
        stats.setTotalCost(cost);
        stats.setTotalShippingFee(shipping);
        stats.setTotalDiscount(discount);
        stats.setGrossProfit(grossProfit);
        stats.setNetProfit(netProfit);
        stats.setProfitMargin(Math.round(profitMargin * 100.0) / 100.0);
        return stats;
    }

    @Override
    public List<ProfitTrendDTO> getProfitTrend(Integer days) {
        int range = days == null || days <= 0 ? 7 : days;
        LocalDate today = LocalDate.now();
        LocalDate firstDay = today.minusDays(range - 1L);
        List<MerchantOrderProfit> profits = findMerchantProfitOrders(firstDay.atStartOfDay());
        Map<LocalDate, ProfitTrendDTO> dayMap = new LinkedHashMap<>();
        for (LocalDate date = firstDay; !date.isAfter(today); date = date.plusDays(1)) {
            ProfitTrendDTO dto = new ProfitTrendDTO();
            dto.setDate(date.toString());
            dto.setSales(0L);
            dto.setCost(0L);
            dto.setShippingFee(0L);
            dto.setNetProfit(0L);
            dayMap.put(date, dto);
        }
        for (MerchantOrderProfit profit : profits) {
            if (profit.getCreatedAt() == null) continue;
            ProfitTrendDTO dto = dayMap.get(profit.getCreatedAt().toLocalDate());
            if (dto == null) continue;
            dto.setSales(dto.getSales() + profit.getSales());
            dto.setCost(dto.getCost() + profit.getCost());
            dto.setShippingFee(dto.getShippingFee() + profit.getShipping());
            dto.setNetProfit(dto.getNetProfit() + profit.getSales() - profit.getCost() - profit.getShipping());
        }
        return new ArrayList<>(dayMap.values());
    }

    private List<MerchantOrderProfit> findMerchantProfitOrders(LocalDateTime startTime) {
        Long merchantId = UserContext.getUser();
        List<Long> merchantOrderIds = findMerchantOrderIds(merchantId);
        if (merchantOrderIds.isEmpty()) return Collections.emptyList();

        List<Order> orders = lambdaQuery()
                .in(Order::getId, merchantOrderIds)
                .in(Order::getStatus, 4, 6)
                .and(scope -> scope.ne(Order::getOrderType, 2).or().isNull(Order::getOrderType))
                .ge(startTime != null, Order::getCreateTime, startTime)
                .list();
        if (orders.isEmpty()) return Collections.emptyList();

        List<Long> orderIds = orders.stream().map(Order::getId).collect(Collectors.toList());
        Map<Long, List<OrderDetail>> details = groupOrderDetails(orderIds);
        Map<Long, Long> shipping = orderLogisticsService.lambdaQuery()
                .select(OrderLogistics::getOrderId, OrderLogistics::getShippingFee)
                .in(OrderLogistics::getOrderId, orderIds).list().stream()
                .collect(Collectors.groupingBy(OrderLogistics::getOrderId,
                        Collectors.summingLong(row -> row.getShippingFee() == null ? 0L : row.getShippingFee())));
        return orders.stream()
                .map(order -> MerchantOrderProfit.allocate(order, details.getOrDefault(order.getId(), Collections.emptyList()),
                        shipping.getOrDefault(order.getId(), 0L), merchantId))
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
    }

    private List<Long> findMerchantOrderIds(Long merchantId) {
        if (merchantId == null) return Collections.emptyList();
        // Attribute historical purchases using their order snapshots, including deleted items.
        return detailService.lambdaQuery().select(OrderDetail::getOrderId)
                .eq(OrderDetail::getMerchantId, merchantId).list().stream()
                .map(OrderDetail::getOrderId).distinct().collect(Collectors.toList());
    }

    private Map<Long, List<OrderDetail>> groupOrderDetails(List<Long> orderIds) {
        if (orderIds.isEmpty()) return Collections.emptyMap();
        return detailService.lambdaQuery()
                .select(OrderDetail::getOrderId, OrderDetail::getMerchantId, OrderDetail::getPrice,
                        OrderDetail::getNum, OrderDetail::getCostPrice)
                .in(OrderDetail::getOrderId, orderIds).list().stream()
                .collect(Collectors.groupingBy(OrderDetail::getOrderId));
    }

    private Map<LocalDate, Long> merchantSalesByDay(long merchantId, List<Order> orders) {
        List<Order> paidOrders = orders.stream().filter(order -> countsAsMerchantSale(order.getStatus()))
                .collect(Collectors.toList());
        Map<Long, List<OrderDetail>> details = groupOrderDetails(
                paidOrders.stream().map(Order::getId).collect(Collectors.toList()));
        Map<LocalDate, Long> sales = new HashMap<>();
        for (Order order : paidOrders) {
            MerchantOrderProfit profit = MerchantOrderProfit.allocate(order,
                    details.getOrDefault(order.getId(), Collections.emptyList()), 0, merchantId);
            if (profit != null) sales.merge(merchantOrderDay(order), profit.getSales(), Long::sum);
        }
        return sales;
    }

    private LocalDateTime merchantDayBoundaryUtc(LocalDate day) {
        // Order timestamps are stored in UTC. Define the reporting day in the store's service timezone.
        return day.atStartOfDay(ZoneId.systemDefault()).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    private LocalDate merchantOrderDay(Order order) {
        return order.getCreateTime().atOffset(ZoneOffset.UTC).atZoneSameInstant(ZoneId.systemDefault()).toLocalDate();
    }

    private boolean countsAsMerchantSale(Integer status) {
        if (status == null) return false;
        switch (status) {
            case 2: // Paid, pending shipment
            case 3: // Shipped
            case 4: // Completed
            case 6: // Reviewed
            case 7: // Return requested
            case 8: // Return rejected
                return true;
            default:
                return false;
        }
    }

    private String getStatusText(Integer status) {
        if (status == null) return "未知";
        switch (status) {
            case 1: return "待付款";
            case 2: return "待发货";
            case 3: return "已到货";
            case 4: return "交易成功";
            case 5: return "已关闭";
            case 6: return "已评价";
            case 7: return "退货审核中";
            case 8: return "退货被拒绝";
            default: return "未知";
        }
    }

    // ===== 优惠券状态管理 =====

    private void markCouponOrdered(Long couponId, Long userId, Long orderId) {
        UserCoupon userCoupon = userCouponMapper.selectOne(
                new LambdaQueryWrapper<UserCoupon>()
                        .eq(UserCoupon::getUserId, userId)
                        .eq(UserCoupon::getCouponId, couponId)
                        .eq(UserCoupon::getStatus, 1));
        if (userCoupon != null) {
            userCoupon.setStatus(2); // 已下单
            userCoupon.setOrderId(orderId);
            userCouponMapper.updateById(userCoupon);
        }
    }

    private void markCouponPaid(Long couponId, Long userId, Long orderId) {
        LambdaQueryWrapper<UserCoupon> wrapper = new LambdaQueryWrapper<UserCoupon>()
                .eq(UserCoupon::getUserId, userId)
                .eq(UserCoupon::getCouponId, couponId)
                .eq(UserCoupon::getStatus, 2);
        if (orderId != null) {
            wrapper.eq(UserCoupon::getOrderId, orderId);
        }
        UserCoupon userCoupon = userCouponMapper.selectOne(wrapper);
        if (userCoupon != null) {
            userCoupon.setStatus(3); // 已支付
            userCoupon.setUseTime(LocalDateTime.now());
            userCouponMapper.updateById(userCoupon);
            // 更新优惠券已使用数量
            Coupon coupon = couponMapper.selectById(couponId);
            if (coupon != null) {
                coupon.setUsedCount(coupon.getUsedCount() + 1);
                couponMapper.updateById(coupon);
            }
        }
    }

    private void revertCouponToUnused(Long couponId, Long userId, Long orderId) {
        LambdaQueryWrapper<UserCoupon> wrapper = new LambdaQueryWrapper<UserCoupon>()
                .eq(UserCoupon::getUserId, userId)
                .eq(UserCoupon::getCouponId, couponId)
                .in(UserCoupon::getStatus, 2, 3);
        if (orderId != null) {
            wrapper.eq(UserCoupon::getOrderId, orderId);
        }
        UserCoupon userCoupon = userCouponMapper.selectOne(wrapper);
        if (userCoupon != null) {
            userCoupon.setStatus(1); // 未使用
            userCoupon.setOrderId(null);
            userCoupon.setUseTime(null);
            userCouponMapper.updateById(userCoupon);
        }
        // 如果是秒杀券，回退Redis库存
        Coupon coupon = couponMapper.selectById(couponId);
        if (coupon != null && coupon.getCouponType() != null && coupon.getCouponType() == 2) {
            revertSeckillCouponRedisStock(couponId, userId);
        }
    }

    @Override
    public void releaseOrderCouponAfterFullRefund(Order order) {
        if (order.getCouponId() != null) {
            revertCouponToUnused(order.getCouponId(), order.getUserId(), order.getId());
        }
    }

    /**
     * 回退秒杀券Redis库存
     * 注意：秒杀券在这里只回退Redis的userCount和orderSet，不回退stockKey
     * 因为秒杀券的stockKey回退已在 cancelOrder 的 orderType=2 分支中通过 sold_stock 重新计算处理
     * 此方法仅在秒杀商品订单（orderType=3）取消时调用，用于回退其关联的秒杀券
     */
    private void revertSeckillCouponRedisStock(Long couponId, Long userId) {
        // 1. DB: sold_stock - 1（原子操作）
        seckillCouponMapper.update(null,
                new LambdaUpdateWrapper<SeckillCoupon>()
                        .eq(SeckillCoupon::getCouponId, couponId)
                        .setSql("sold_stock = GREATEST(0, sold_stock - 1)"));
        // 2. 重新读取DB计算剩余库存并同步Redis
        SeckillCoupon seckillCoupon = seckillCouponMapper.selectById(couponId);
        if (seckillCoupon != null && seckillCoupon.getRushEndTime() != null
                && seckillCoupon.getRushEndTime().isAfter(LocalDateTime.now())) {
            int dbStock = seckillCoupon.getSeckillStock() != null ? seckillCoupon.getSeckillStock() : 0;
            int soldStock = seckillCoupon.getSoldStock() != null ? seckillCoupon.getSoldStock() : 0;
            int remaining = Math.max(0, dbStock - soldStock);
            long ttl = Duration.between(LocalDateTime.now(), seckillCoupon.getRushEndTime()).getSeconds();
            if (ttl > 0) {
                String stockKey = RedisConstants.SECKILL_COUPON_STOCK_KEY + couponId;
                stringRedisTemplate.opsForValue().set(stockKey, String.valueOf(remaining), ttl, TimeUnit.SECONDS);
            }
        }
        // 3. 恢复用户已领数量
        String userCountKey = RedisConstants.SECKILL_COUPON_USER_COUNT_KEY + couponId + ":" + userId;
        stringRedisTemplate.opsForValue().decrement(userCountKey);
        // 4. 移除订单集合中的用户
        String orderKey = RedisConstants.SECKILL_COUPON_ORDER_KEY + couponId;
        stringRedisTemplate.opsForSet().remove(orderKey, userId.toString());
        log.info("回退秒杀券Redis库存: couponId={}, userId={}", couponId, userId);
    }

    /** Shared policy for automatic expiry; terminal writes still use the existing transaction proxy. */
    @Override
    public void reconcileTimeoutOrder(Long orderId) {
        reconcileUnpaidOrder(getById(orderId));
    }

    @Override
    public boolean reconcileDelayedOrder(Long orderId) {
        Order order = getById(orderId);
        if (order == null || !Integer.valueOf(1).equals(order.getStatus())) return true;
        if (order.getCreateTime() == null ||
                order.getCreateTime().isAfter(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(30))) return false;
        return reconcileUnpaidOrder(order);
    }

    @Override
    public boolean reconcileSeckillTimeout(Long orderId) {
        Order order = getById(orderId);
        if (order == null || (!Integer.valueOf(2).equals(order.getOrderType())
                && !Integer.valueOf(3).equals(order.getOrderType()))) {
            return true;
        }
        return reconcileUnpaidOrder(order);
    }

    private boolean reconcileUnpaidOrder(Order order) {
        if (order == null || !Integer.valueOf(1).equals(order.getStatus())) return true;
        Long orderId = order.getId();
        Integer paymentStatus;
        try {
            paymentStatus = payClient.closeForOrderTimeout(orderId, order.getUserId(), order.getTotalFee());
        } catch (RuntimeException closeFailure) {
            log.warn("自动关单暂缓，无法确认支付已关闭: orderId={}", orderId, closeFailure);
            return false;
        }
        if (Integer.valueOf(3).equals(paymentStatus)) {
            transactionalOrders.getObject().markOrderPaySuccess(orderId);
        } else if (Integer.valueOf(2).equals(paymentStatus)) {
            transactionalOrders.getObject().cancelOrder(orderId);
        } else {
            log.warn("自动关单暂缓，支付尚未关闭或结果未知: orderId={}, payStatus={}", orderId, paymentStatus);
            return false;
        }
        return true;
    }

    /**
     * 自动核对超时未支付的订单（创建时间超过30分钟且状态仍为待付款）
     */
    private void closeTimeoutOrders(Long userId) {
        // Order.create_time is generated by MySQL CURRENT_TIMESTAMP in UTC. Compare in that
        // same wall-clock basis; JVM timezone is Asia/Shanghai in workstation containers.
        LocalDateTime timeout = LocalDateTime.now(ZoneOffset.UTC).minusMinutes(30);
        List<Order> timeoutOrders = lambdaQuery()
                .eq(Order::getUserId, userId)
                .eq(Order::getStatus, 1)
                .lt(Order::getCreateTime, timeout)
                .list();
        for (Order order : timeoutOrders) {
            transactionalOrders.getObject().reconcileTimeoutOrder(order.getId());
            log.info("已核对超时订单支付状态: orderId={}", order.getId());
        }
    }

    /**
     * 用户申请退款（待发货状态，直接退款成功）
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void applyRefund(Long orderId) {
        if (storePackages != null && storePackages.routeLegacy(orderId, false, "refund", null)) return;
        Long userId = UserContext.getUser();
        Order order = getById(orderId);
        if (order == null) {
            throw new BizIllegalException("订单不存在");
        }
        if (!order.getUserId().equals(userId)) {
            throw new BizIllegalException("无权操作此订单");
        }
        if (order.getStatus() != 2) {
            throw new BizIllegalException("只有待发货订单可以申请退款");
        }
        closeOrderForRefund(order, true);
        // 退回余额
        refundBalance(order);
        // Refund is idempotent by order key; do it before remote inventory restoration.
        if (order.usesSkuInventory() && (order.getOrderType() == null || order.getOrderType() == 1)) restoreStock(order);
        // 恢复库存
        if (!order.usesSkuInventory() || (order.getOrderType() != null && order.getOrderType() != 1)) restoreStock(order);
        // 恢复优惠券
        if (order.getCouponId() != null) {
            revertCouponToUnused(order.getCouponId(), order.getUserId(), order.getId());
        }
        log.info("用户申请退款成功（待发货直接退款）: orderId={}", orderId);
    }

    /**
     * 用户申请退货（已到货状态，需要商家审核）
     */
    @Override
    public void applyReturn(Long orderId) {
        if (storePackages != null && storePackages.routeLegacy(orderId, false, "return", null)) return;
        Long userId = UserContext.getUser();
        Order order = getById(orderId);
        if (order == null) {
            throw new BizIllegalException("订单不存在");
        }
        if (!order.getUserId().equals(userId)) {
            throw new BizIllegalException("无权操作此订单");
        }
        if (order.getStatus() != 3 && order.getStatus() != 8) {
            throw new CommonException("只有已到货或退货被拒绝的订单可以申请退货", 409);
        }
        updateReturnState(order, 7);
        log.info("用户申请退货，等待商家审核: orderId={}", orderId);
    }

    /**
     * 用户取消退货（审核前可取消）
     */
    @Override
    public void cancelReturn(Long orderId) {
        if (storePackages != null && storePackages.routeLegacy(orderId, false, "cancel-return", null)) return;
        Long userId = UserContext.getUser();
        Order order = getById(orderId);
        if (order == null) {
            throw new BizIllegalException("订单不存在");
        }
        if (!order.getUserId().equals(userId)) {
            throw new BizIllegalException("无权操作此订单");
        }
        if (order.getStatus() != 7) {
            throw new CommonException("只有退货审核中的订单可以取消退货", 409);
        }
        updateReturnState(order, 3);
        log.info("用户取消退货，订单恢复为已到货: orderId={}", orderId);
    }

    /**
     * 商家审核通过退货
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void approveReturn(Long orderId) {
        if (storePackages != null && storePackages.routeLegacy(orderId, true, "approve-return", null)) return;
        Order order = getById(orderId);
        if (order == null) {
            throw new BizIllegalException("订单不存在");
        }
        checkMerchantRefundOwnership(order);
        if (order.getStatus() != 7) {
            throw new CommonException("订单状态不允许审核退货", 409);
        }
        closeOrderForRefund(order, false);
        if (order.usesSkuInventory() && (order.getOrderType() == null || order.getOrderType() == 1)) {
            inventoryReturns.authorize(orderId, UserContext.getUser());
        }
        // 退回余额
        refundBalance(order);
        // Return approval is not proof of physical receipt. Keep SKU stock deducted until received.
        if (!order.usesSkuInventory() || (order.getOrderType() != null && order.getOrderType() != 1)) restoreStock(order);
        // 恢复优惠券
        if (order.getCouponId() != null) {
            revertCouponToUnused(order.getCouponId(), order.getUserId(), order.getId());
        }
        log.info("商家审核退货通过: orderId={}", orderId);
    }

    /**
     * 商家拒绝退货
     */
    @Override
    public void rejectReturn(Long orderId) {
        if (storePackages != null && storePackages.routeLegacy(orderId, true, "reject-return", null)) return;
        Order order = getById(orderId);
        if (order == null) {
            throw new BizIllegalException("订单不存在");
        }
        checkMerchantRefundOwnership(order);
        if (order.getStatus() != 7) {
            throw new CommonException("订单状态不允许审核退货", 409);
        }
        updateReturnState(order, 8);
        log.info("商家拒绝退货，订单状态变为退货被拒绝: orderId={}", orderId);
    }

    /**
     * 用户确认收货
     */
    @Override
    public void confirmReceive(Long orderId) {
        if (storePackages != null && storePackages.routeLegacy(orderId, false, "confirm", null)) return;
        Long userId = UserContext.getUser();
        Order order = getById(orderId);
        if (order == null) {
            throw new BizIllegalException("订单不存在");
        }
        if (!order.getUserId().equals(userId)) {
            throw new BizIllegalException("无权操作此订单");
        }
        if (order.getStatus() != 3 && order.getStatus() != 8) {
            throw new BizIllegalException("只有已到货或退货被拒绝的订单可以确认收货");
        }
        boolean changed = lambdaUpdate().set(Order::getStatus, 4).set(Order::getEndTime, LocalDateTime.now())
                .eq(Order::getId, orderId).eq(Order::getStatus, order.getStatus()).update();
        if (!changed) throw new CommonException("订单状态已变化，请刷新后再操作", 409);
        log.info("用户确认收货: orderId={}", orderId);
    }

    /**
     * 用户评价订单后更新状态为已评价
     */
    @Override
    public void commentOrder(Long orderId) {
        if (orderReviews == null) throw new BizIllegalException("评价状态服务不可用");
        orderReviews.complete(orderId);
    }

    /**
     * 查询用户所有已完成订单中的 item_id 去重列表
     * 已完成订单状态：4（交易成功）、6（已评价）
     * 仅查询商品订单（orderType=1）和秒杀商品订单（orderType=3），排除优惠券购买订单
     * 用于 US-AT-17 排除已购买的商品
     */
    @Override
    public List<Long> queryUserOrderItemIds(Long userId) {
        if (userId == null) {
            return CollUtils.emptyList();
        }
        // 1.查询用户已完成的订单（交易成功=4、已评价=6）
        List<Order> orders = lambdaQuery()
                .eq(Order::getUserId, userId)
                .in(Order::getStatus, 4, 6)
                .in(Order::getOrderType, 1, 3)
                .list();
        if (CollUtils.isEmpty(orders)) {
            return CollUtils.emptyList();
        }
        // 2.提取订单ID
        Set<Long> orderIds = orders.stream().map(Order::getId).collect(Collectors.toSet());
        // 3.查询订单详情，提取 item_id 去重
        List<OrderDetail> details = detailService.lambdaQuery()
                .in(OrderDetail::getOrderId, orderIds)
                .list();
        if (CollUtils.isEmpty(details)) {
            return CollUtils.emptyList();
        }
        return details.stream()
                .map(OrderDetail::getItemId)
                .filter(itemId -> itemId != null)
                .distinct()
                .collect(Collectors.toList());
    }

    private void updateReturnState(Order order, int targetStatus) {
        boolean changed = lambdaUpdate().set(Order::getStatus, targetStatus)
                .eq(Order::getId, order.getId()).eq(Order::getStatus, order.getStatus()).update();
        if (!changed) throw new CommonException("订单状态已变化，请刷新后再操作", 409);
    }

    private void closeOrderForRefund(Order order, boolean requireUnshipped) {
        boolean changed = lambdaUpdate().set(Order::getStatus, 5).set(Order::getCloseTime, LocalDateTime.now())
                .eq(Order::getId, order.getId()).eq(Order::getStatus, order.getStatus())
                .isNull(requireUnshipped, Order::getConsignTime).update();
        if (!changed) throw new CommonException("订单状态已变化，退款前请重新核验", 409);
    }

    private void refundBalance(Order order) {
        walletOrderRefundService.refund(order, UserContext.getUser());
        log.info("退款到余额成功: userId={}, orderId={}, amount={}",
                order.getUserId(), order.getId(), order.getTotalFee());
    }

    /**
     * 恢复库存（通用方法）
     */
    private void restoreStock(Order order) {
        if (order.usesSkuInventory() && (order.getOrderType() == null || order.getOrderType() == 1)) {
            if (order.getConsignTime() == null) inventoryRecovery.enqueue(order.getId(), "UNSHIPPED_REFUND");
            return;
        }
        if (order.getOrderType() == null || order.getOrderType() == 1) {
            legacyStockRelease.release(order, null, null);
            return;
        }
        List<OrderDetail> details = detailService.lambdaQuery()
                .eq(OrderDetail::getOrderId, order.getId()).list();
        if (!details.isEmpty()) {
            List<OrderDetailDTO> detailDTOS = details.stream()
                    .map(d -> new OrderDetailDTO()
                            .setItemId(d.getItemId())
                            .setNum(d.getNum()))
                    .collect(Collectors.toList());
            try {
                itemClient.restoreStock(detailDTOS);
            } catch (Exception e) {
                log.error("恢复库存失败，订单id：{}", order.getId(), e);
            }
        }
    }

    @Override
    public PageDTO<MerchantOrderVO> queryUserOrderPage(Long userId, int page, int size, Integer status,
                                                    Long orderId, LocalDate from, LocalDate through) {
        if (page < 1 || size < 1 || size > 100 || (from != null && through != null && from.isAfter(through))) {
            throw new BadRequestException("分页或日期范围无效");
        }
        // 自动关闭超时未支付的订单（创建时间超过30分钟且状态仍为待付款）
        closeTimeoutOrders(userId);

        LambdaQueryWrapper<Order> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(Order::getUserId, userId)
               .eq(Order::getUserDeleted, 0);  // 过滤用户已删除的订单
        if (orderId != null) wrapper.eq(Order::getId, orderId);
        if (from != null) wrapper.ge(Order::getCreateTime, from.atStartOfDay());
        if (through != null) wrapper.le(Order::getCreateTime, through.atTime(LocalTime.MAX));
        if (status != null) {
            wrapper.eq(Order::getStatus, status);
        }
        wrapper.orderByDesc(Order::getCreateTime);
        Page<Order> orderPage = page(new Page<>(page, size), wrapper);
        List<Long> ids = orderPage.getRecords().stream().map(Order::getId).collect(Collectors.toList());
        Map<Long,List<OrderDetail>> linesByOrder = ids.isEmpty() ? Collections.emptyMap() :
                detailService.lambdaQuery().in(OrderDetail::getOrderId, ids).orderByAsc(OrderDetail::getId).list()
                        .stream().collect(Collectors.groupingBy(OrderDetail::getOrderId));
        Map<Long,List<Map<String,Object>>> packagesByOrder = storePackages == null ? Collections.emptyMap() :
                storePackages.existingForBuyerPage(linesByOrder);

        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        List<MerchantOrderVO> list = orderPage.getRecords().stream().map(order -> {
            MerchantOrderVO vo = new MerchantOrderVO()
                    .setId(order.getId())
                    .setTotalFee(order.getTotalFee())
                    .setPaymentType(order.getPaymentType())
                    .setUserId(order.getUserId())
                    .setStatus(order.getStatus())
                    .setStatusText(getStatusText(order.getStatus()))
                    .setOrderType(order.getOrderType() != null ? order.getOrderType() : 1)
                    .setCreateTime(order.getCreateTime() != null ? order.getCreateTime().format(formatter) : null)
                    .setPayTime(order.getPayTime() != null ? order.getPayTime().format(formatter) : null)
                    .setConsignTime(order.getConsignTime() != null ? order.getConsignTime().format(formatter) : null);
            List<OrderDetail> lines = linesByOrder.getOrDefault(order.getId(), Collections.emptyList());
            vo.setOrderDetails(com.hmall.common.utils.BeanUtils.copyList(lines, MerchantOrderVO.OrderDetailVO.class));
            if (order.getOrderType() != null && order.getOrderType() == 2) {
                vo.setItemName("优惠券购买订单");
                vo.setItemCount(1);
            } else {
                boolean seckill = Integer.valueOf(3).equals(order.getOrderType());
                if (!lines.isEmpty()) vo.setItemName((seckill ? "[秒杀] " : "") + lines.get(0).getName());
                else if (seckill) vo.setItemName("[秒杀] 秒杀商品订单");
                vo.setItemCount(lines.isEmpty() && seckill ? 1 : lines.stream().mapToInt(OrderDetail::getNum).sum());
                if (storePackages != null && !lines.isEmpty() && lines.stream().allMatch(line -> line.getMerchantId() != null)) {
                    vo.setPackageAware(true);
                    vo.setCrossShop(lines.stream().map(OrderDetail::getMerchantId).distinct().count() > 1);
                    vo.setPackages(packagesByOrder.getOrDefault(order.getId(), Collections.emptyList()));
                }
            }
            return vo;
        }).collect(Collectors.toList());
        return PageDTO.of(orderPage.getTotal(), orderPage.getPages(), list);
    }

    /**
     * 商品被物理删除时，标记所有引用该商品的 order_detail 快照
     * <p>将 name 改为 "【原商品名】商品已删除"，image 改为占位图。
     * <p>幂等设计：name NOT LIKE '【%】商品已删除' 避免重复添加前缀。
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void markItemDeletedInOrders(Long itemId, String itemName) {
        if (itemId == null) {
            return;
        }
        // 查询所有引用该商品且未标记过的订单详情
        List<OrderDetail> details = detailService.lambdaQuery()
                .eq(OrderDetail::getItemId, itemId)
                .notLike(OrderDetail::getName, "】商品已删除")
                .list();
        if (details == null || details.isEmpty()) {
            log.info("商品删除标记订单快照：无引用记录, itemId={}", itemId);
            return;
        }
        // 拼接删除标记名（保留原商品名便于追溯）
        String safeName = (itemName == null || itemName.trim().isEmpty())
                ? "商品" : itemName.trim();
        String deletedName = "【" + safeName + "】商品已删除";
        String placeholderImage = "/uploads/items/deleted.jpg";
        // 批量更新
        detailService.lambdaUpdate()
                .eq(OrderDetail::getItemId, itemId)
                .notLike(OrderDetail::getName, "】商品已删除")
                .set(OrderDetail::getName, deletedName)
                .set(OrderDetail::getImage, placeholderImage)
                .update();
        log.info("商品删除标记订单快照成功: itemId={}, 更新记录数={}", itemId, details.size());
    }

    /**
     * 允许用户删除的订单状态：4=交易成功、5=已关闭、6=已评价、8=退货被拒绝
     */
    private static final List<Integer> DELETABLE_STATUS = java.util.Arrays.asList(4, 5, 6, 8);

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteOrder(Long orderId) {
        Long userId = UserContext.getUser();
        Order order = getById(orderId);
        if (order == null) {
            throw new BizIllegalException("订单不存在");
        }
        if (!order.getUserId().equals(userId)) {
            throw new BizIllegalException("无权操作他人订单");
        }
        if (!DELETABLE_STATUS.contains(order.getStatus())) {
            throw new BizIllegalException("当前订单状态不允许删除，仅允许删除已完成/已关闭/已评价/退货被拒绝的订单");
        }
        if (order.getUserDeleted() != null && order.getUserDeleted() == 1) {
            return; // 已在回收站，幂等返回
        }
        boolean success = lambdaUpdate()
                .set(Order::getUserDeleted, 1)
                .eq(Order::getId, orderId)
                .eq(Order::getUserId, userId)
                .eq(Order::getUserDeleted, 0)
                .update();
        if (success) {
            log.info("用户删除订单: orderId={}, userId={}", orderId, userId);
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public int batchDeleteOrders(List<Long> orderIds) {
        if (orderIds == null || orderIds.isEmpty()) {
            return 0;
        }
        Long userId = UserContext.getUser();
        // 查询这些订单中属于当前用户、状态允许删除、且未删除的
        List<Order> orders = lambdaQuery()
                .in(Order::getId, orderIds)
                .eq(Order::getUserId, userId)
                .in(Order::getStatus, DELETABLE_STATUS)
                .eq(Order::getUserDeleted, 0)
                .list();
        if (orders.isEmpty()) {
            return 0;
        }
        List<Long> validIds = orders.stream().map(Order::getId).collect(Collectors.toList());
        boolean success = lambdaUpdate()
                .set(Order::getUserDeleted, 1)
                .in(Order::getId, validIds)
                .eq(Order::getUserId, userId)
                .eq(Order::getUserDeleted, 0)
                .update();
        if (success) {
            log.info("用户批量删除订单: ids={}, userId={}, 数量={}", validIds, userId, validIds.size());
            return validIds.size();
        }
        return 0;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void restoreOrder(Long orderId) {
        Long userId = UserContext.getUser();
        Order order = getById(orderId);
        if (order == null) {
            throw new BizIllegalException("订单不存在");
        }
        if (!order.getUserId().equals(userId)) {
            throw new BizIllegalException("无权操作他人订单");
        }
        if (order.getUserDeleted() == null || order.getUserDeleted() == 0) {
            return; // 不在回收站，幂等返回
        }
        boolean success = lambdaUpdate()
                .set(Order::getUserDeleted, 0)
                .eq(Order::getId, orderId)
                .eq(Order::getUserId, userId)
                .eq(Order::getUserDeleted, 1)
                .update();
        if (success) {
            log.info("用户恢复订单: orderId={}, userId={}", orderId, userId);
        }
    }

    @Override
    public PageDTO<MerchantOrderVO> queryTrashOrderPage(Long userId, int page, int size) {
        LambdaQueryWrapper<Order> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(Order::getUserId, userId)
               .eq(Order::getUserDeleted, 1)
               .orderByDesc(Order::getUpdateTime);
        Page<Order> orderPage = page(new Page<>(page, size), wrapper);

        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        List<MerchantOrderVO> list = orderPage.getRecords().stream().map(order -> {
            MerchantOrderVO vo = new MerchantOrderVO()
                    .setId(order.getId())
                    .setTotalFee(order.getTotalFee())
                    .setPaymentType(order.getPaymentType())
                    .setUserId(order.getUserId())
                    .setStatus(order.getStatus())
                    .setStatusText(getStatusText(order.getStatus()))
                    .setOrderType(order.getOrderType() != null ? order.getOrderType() : 1)
                    .setCreateTime(order.getCreateTime() != null ? order.getCreateTime().format(formatter) : null)
                    .setPayTime(order.getPayTime() != null ? order.getPayTime().format(formatter) : null)
                    .setConsignTime(order.getConsignTime() != null ? order.getConsignTime().format(formatter) : null);
            if (order.getOrderType() != null && order.getOrderType() == 2) {
                vo.setItemName("优惠券购买订单");
                vo.setItemCount(1);
            } else if (order.getOrderType() != null && order.getOrderType() == 3) {
                List<OrderDetail> details = detailService.lambdaQuery()
                        .eq(OrderDetail::getOrderId, order.getId()).list();
                if (details != null && !details.isEmpty()) {
                    vo.setItemName("[秒杀] " + details.get(0).getName());
                    vo.setItemCount(details.stream().mapToInt(OrderDetail::getNum).sum());
                } else {
                    vo.setItemName("[秒杀] 秒杀商品订单");
                    vo.setItemCount(1);
                }
            } else {
                List<OrderDetail> details = detailService.lambdaQuery()
                        .eq(OrderDetail::getOrderId, order.getId()).list();
                if (details != null && !details.isEmpty()) {
                    vo.setItemName(details.get(0).getName());
                    vo.setItemCount(details.stream().mapToInt(OrderDetail::getNum).sum());
                }
            }
            return attachPackages(vo, false);
        }).collect(Collectors.toList());
        return PageDTO.of(orderPage.getTotal(), orderPage.getPages(), list);
    }
    private MerchantOrderVO attachPackages(MerchantOrderVO vo, boolean merchant) {
        if (storePackages == null || Integer.valueOf(2).equals(vo.getOrderType())) return vo;
        List<OrderDetail> lines=detailService.lambdaQuery().eq(OrderDetail::getOrderId,vo.getId()).list();
        if(lines.isEmpty() || lines.stream().anyMatch(d->d.getMerchantId()==null))return vo;
        vo.setPackageAware(true);
        vo.setCrossShop(lines.stream().map(OrderDetail::getMerchantId).distinct().count()>1);
        vo.setPackages(storePackages.list(vo.getId(),merchant));
        return vo;
    }

}
