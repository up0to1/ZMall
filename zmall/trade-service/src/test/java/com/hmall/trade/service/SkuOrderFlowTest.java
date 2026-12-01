package com.hmall.trade.service;

import com.hmall.api.client.*;
import com.hmall.api.dto.*;
import com.hmall.common.utils.*;
import com.hmall.trade.domain.dto.OrderFormDTO;
import com.hmall.trade.domain.po.*;
import com.hmall.trade.mapper.*;
import com.hmall.trade.service.impl.OrderServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.beans.factory.ObjectProvider;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import org.mybatis.spring.SqlSessionTemplate;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Exercises the real createOrder path; only legacy persistence and external services are boundary doubles. */
class SkuOrderFlowTest {
    private TradeInventoryFixture fixture;
    private ItemClient items;
    private IOrderDetailService details;
    private InventoryRecoveryService recovery;
    private OrderServiceImpl target;
    private IOrderService orders;
    private final List<OrderDetail> savedRows = new ArrayList<>();
    private Order savedOrder;
    private OrderMapper orderMapper;
    private int legacyRestored;
    @BeforeEach void setup() throws Exception {
        fixture = new TradeInventoryFixture(); fixture.migrate(); UserContext.setUser(20L);
        fixture.migrate("003_return_receipts.sql");
        fixture.jdbc.execute("CREATE TABLE `order` (id BIGINT PRIMARY KEY,total_fee INT,post_fee INT,payment_type INT,user_id BIGINT,"
                + "coupon_id BIGINT,discount_amount INT,order_type INT,status INT,create_time DATETIME,pay_time DATETIME,"
                + "consign_time DATETIME,end_time DATETIME,close_time DATETIME,comment_time DATETIME,update_time DATETIME,user_deleted INT)");
        fixture.jdbc.execute("CREATE TABLE order_detail (id BIGINT AUTO_INCREMENT PRIMARY KEY,order_id BIGINT,item_id BIGINT,sku_id BIGINT,"
                + "num INT,name VARCHAR(200),price INT,cost_price INT,image VARCHAR(300),merchant_id BIGINT,create_time DATETIME,update_time DATETIME)");
        var configuration = new MybatisConfiguration(); configuration.addMapper(OrderMapper.class); configuration.addMapper(OrderDetailMapper.class);
        var factory = new MybatisSqlSessionFactoryBean(); factory.setConfiguration(configuration); factory.setDataSource(fixture.jdbc.getDataSource());
        var session = new SqlSessionTemplate(factory.getObject());
        orderMapper = session.getMapper(OrderMapper.class);
        var detailMapper = session.getMapper(OrderDetailMapper.class);
        items = mock(ItemClient.class); details = mock(IOrderDetailService.class);
        doAnswer(invocation -> {
            Collection<OrderDetailDTO> rows = invocation.getArgument(0);
            for (OrderDetailDTO row : rows) legacyRestored += row.getNum();
            return null;
        }).when(items).restoreStock(anyCollection());
        when(details.lambdaQuery()).thenAnswer(invocation -> new LambdaQueryChainWrapper<>(detailMapper));
        recovery = new InventoryRecoveryService(fixture.jdbc, fixture.manager, items);
        target = spy(new OrderServiceImpl(items, mock(UserClient.class), details, mock(RabbitMqHelper.class),
                mock(UserCouponMapper.class), mock(CouponMapper.class), mock(SeckillItemMapper.class),
                mock(SeckillCouponMapper.class), mock(ICouponService.class), mock(IOrderLogisticsService.class),
                mock(StringRedisTemplate.class)) {
            @Override public boolean save(Order order) {
                order.setId(901L); savedOrder = order;
                return orderMapper.insert(order) == 1;
            }
        });
        ReflectionTestUtils.setField(target, "baseMapper", orderMapper);
        ReflectionTestUtils.setField(target, "entityClass", Order.class);
        ReflectionTestUtils.setField(target, "payClient", mock(PayClient.class));
        ReflectionTestUtils.setField(target, "walletOrderRefundService", mock(WalletOrderRefundService.class));
        ReflectionTestUtils.setField(target, "storeOperatingGuard", mock(TradeStoreOperatingGuard.class));
        ReflectionTestUtils.setField(target, "inventoryRecovery", recovery);
        ReflectionTestUtils.setField(target, "inventoryReturns", new InventoryReturnReceiptService(fixture.jdbc, fixture.manager, recovery));
        var skuClient = mock(SkuClient.class); ReflectionTestUtils.setField(target, "skuClient", skuClient);
        var product = new ItemDTO(); product.setId(1L); product.setName("shirt"); product.setPrice(9999);
        product.setCostPrice(500); product.setCreater(7L); product.setStatus(1); product.setItemType(1);
        when(items.queryItemByIds(anyCollection())).thenReturn(List.of(product));
        List<SkuDTO> variants = new ArrayList<>();
        for (long id : new long[]{101, 102}) {
            var sku = new SkuDTO(); sku.setId(id); sku.setSpuId(1L); sku.setName("size-" + id);
            sku.setPrice(id == 101 ? 1000 : 1500); sku.setStock(10); sku.setStatus(1); sku.setRevision(0L); variants.add(sku);
        }
        when(skuClient.querySkuByIds(anyCollection())).thenReturn(variants);
        when(details.saveBatch(anyCollection())).thenAnswer(invocation -> {
            Collection<OrderDetail> rows = invocation.getArgument(0); savedRows.addAll(rows);
            for (OrderDetail row : rows) detailMapper.insert(row);
            return true;
        });
        var result = new InventoryCommandResultDTO(); result.setOperationId(1L); result.setStatus("SUCCEEDED");
        when(items.executeInventory(any())).thenReturn(result);
        var proxy = new ProxyFactory(target);
        proxy.addAdvice(new TransactionInterceptor(fixture.manager, new AnnotationTransactionAttributeSource()));
        orders = (IOrderService) proxy.getProxy();
        @SuppressWarnings("unchecked") ObjectProvider<IOrderService> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(orders); ReflectionTestUtils.setField(target, "transactionalOrders", provider);
    }
    @AfterEach void cleanup() throws Exception { UserContext.removeUser(); if (fixture != null) fixture.close(); }
    private OrderFormDTO form(boolean multiple) {
        var form = new OrderFormDTO(); form.setPaymentType(3);
        List<OrderDetailDTO> lines = new ArrayList<>();
        lines.add(new OrderDetailDTO().setItemId(1L).setSkuId(101L).setNum(1));
        if (multiple) lines.add(new OrderDetailDTO().setItemId(1L).setSkuId(102L).setNum(2));
        form.setDetails(lines); return form;
    }
    @Test void checkoutPersistsServerSkuPriceAndDeductionSnapshot() {
        assertEquals(901L, orders.createOrder(form(false)));
        assertEquals(1000, savedOrder.getTotalFee());
        assertEquals(1000, savedRows.get(0).getPrice());
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM sku_order_inventory WHERE order_id=901"));
        assertEquals(1,fixture.count("SELECT JSON_CONTAINS_PATH(deduct_payload,'one','$.expectedRevisions.\"101\"') "
                + "FROM sku_order_inventory WHERE order_id=901"));
        assertEquals(0,fixture.count("SELECT JSON_EXTRACT(deduct_payload,'$.expectedRevisions.\"101\"') "
                + "FROM sku_order_inventory WHERE order_id=901"));
    }
    @Test void sameProductDifferentVariantsAreNotCollapsedAtCheckout() {
        orders.createOrder(form(true));
        assertEquals(4000, savedOrder.getTotalFee()); assertEquals(2, savedRows.size());
        assertEquals(102L, savedRows.get(1).getSkuId()); assertEquals(2, savedRows.get(1).getNum());
    }
    @Test void deductionFailureRollsBackOrderAndSnapshot() {
        when(items.executeInventory(any())).thenThrow(new IllegalStateException("source unavailable"));
        assertThrows(RuntimeException.class, () -> orders.createOrder(form(false)));
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM `order` WHERE id=901"));
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM sku_order_inventory WHERE order_id=901"));
    }
    @Test void missingSkuSnapshotTableNeverFallsBackToProductStock() {
        fixture.jdbc.execute("DROP TABLE sku_order_inventory");
        assertThrows(RuntimeException.class, () -> orders.createOrder(form(false)));
        verify(items, never()).deductStock(anyList());
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM `order` WHERE id=901"));
    }
    @Test void cancellationCommitsDurableRecoveryAndRepeatedRequestDoesNotDuplicate() {
        orders.createOrder(form(true));
        orders.cancelOrder(901L); orders.cancelOrder(901L);
        assertEquals(5, fixture.count("SELECT status FROM `order` WHERE id=901"));
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM inventory_recovery_task WHERE order_id=901 AND status='PENDING'"));
        assertEquals(0, legacyRestored);
        assertEquals(1, recovery.retryPending(10));
    }
    @Test void recoveryPersistenceFailureRollsBackCancellation() {
        orders.createOrder(form(false));
        fixture.jdbc.execute("DROP TABLE inventory_recovery_task");
        assertThrows(RuntimeException.class, () -> orders.cancelOrder(901L));
        assertEquals(1, fixture.count("SELECT status FROM `order` WHERE id=901"));
    }
    @Test void approvingReturnDoesNotAddStockBeforePhysicalReceipt() {
        orders.createOrder(form(false)); UserContext.setUser(7L);
        fixture.jdbc.update("UPDATE `order` SET status=7,consign_time=NOW() WHERE id=901");
        orders.approveReturn(901L);
        assertEquals(5, fixture.count("SELECT status FROM `order` WHERE id=901"));
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM inventory_recovery_task"));
        assertEquals(0, legacyRestored);
    }
    @Test void approvedReturnCreatesPersistentMerchantAuthorization() {
        orders.createOrder(form(false)); UserContext.setUser(7L);
        fixture.jdbc.update("UPDATE `order` SET status=7,consign_time=NOW() WHERE id=901");
        orders.approveReturn(901L);
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM inventory_return_authorization WHERE order_id=901 AND merchant_id=7"));
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM inventory_recovery_task"));
    }
    @Test void wholeOrderReturnApprovalCannotAffectAnotherMerchantsLines() {
        orders.createOrder(form(true)); UserContext.setUser(7L);
        fixture.jdbc.update("UPDATE `order` SET status=7,consign_time=NOW() WHERE id=901");
        fixture.jdbc.update("UPDATE order_detail SET merchant_id=8 WHERE sku_id=102");
        assertThrows(com.hmall.common.exception.BizIllegalException.class, () -> orders.approveReturn(901L));
        assertEquals(7, fixture.count("SELECT status FROM `order` WHERE id=901"));
    }
    @Test void legacyMerchantCannotReviewOrRefundAnEntireMixedMerchantOrder() {
        orders.createOrder(form(true));
        UserContext.setUser(7L);
        fixture.jdbc.update("UPDATE order_detail SET merchant_id=8 WHERE sku_id=102");
        fixture.jdbc.update("UPDATE `order` SET status=7,consign_time=NOW() WHERE id=901");
        assertThrows(com.hmall.common.exception.CommonException.class, () -> orders.rejectReturn(901L));
        assertThrows(com.hmall.common.exception.CommonException.class, () -> orders.approveReturn(901L));
        assertEquals(7, fixture.count("SELECT status FROM `order` WHERE id=901"));
        fixture.jdbc.update("UPDATE `order` SET status=3 WHERE id=901");
        assertThrows(com.hmall.common.exception.CommonException.class, () -> orders.refundOrder(901L));
        assertEquals(3, fixture.count("SELECT status FROM `order` WHERE id=901"));
        assertEquals(0, legacyRestored);
        verifyNoInteractions((WalletOrderRefundService) ReflectionTestUtils.getField(target, "walletOrderRefundService"));
    }
    @Test void merchantActionWithoutIdentityFailsClosed() {
        orders.createOrder(form(false)); UserContext.removeUser();
        fixture.jdbc.update("UPDATE `order` SET status=7,consign_time=NOW() WHERE id=901");
        assertThrows(com.hmall.common.exception.BizIllegalException.class, () -> orders.approveReturn(901L));
        assertEquals(7, fixture.count("SELECT status FROM `order` WHERE id=901"));
    }
    @Test void unshippedRefundQueuesOriginalSkuRecovery() {
        orders.createOrder(form(true));
        fixture.jdbc.update("UPDATE `order` SET status=2,pay_time=NOW() WHERE id=901");
        orders.applyRefund(901L);
        assertEquals(5, fixture.count("SELECT status FROM `order` WHERE id=901"));
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM inventory_recovery_task WHERE reason='UNSHIPPED_REFUND' AND status='PENDING'"));
        assertEquals(0, legacyRestored);
    }
    @Test void shippedMerchantRefundWaitsForReturnedGoods() {
        orders.createOrder(form(false)); UserContext.setUser(7L);
        fixture.jdbc.update("UPDATE `order` SET status=3,pay_time=NOW(),consign_time=NOW() WHERE id=901");
        orders.refundOrder(901L);
        assertEquals(5, fixture.count("SELECT status FROM `order` WHERE id=901"));
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM inventory_recovery_task"));
        assertEquals(0, legacyRestored);
    }
    @Test void anotherBuyerCannotCancelSkuOrder() {
        orders.createOrder(form(false)); UserContext.setUser(999L);
        assertThrows(RuntimeException.class, () -> orders.cancelOrder(901L));
        assertEquals(1, fixture.count("SELECT status FROM `order` WHERE id=901"));
    }
    @Test void anotherBuyerCannotCancelLegacyOrderWhenSkuInventoryIsDisabled() {
        orders.createOrder(form(false)); UserContext.setUser(999L);
        assertThrows(com.hmall.common.exception.BizIllegalException.class, () -> orders.cancelOrder(901L));
        assertEquals(1, fixture.count("SELECT status FROM `order` WHERE id=901"));
    }
    @Test void anotherBuyerCannotCommentOnCompletedOrder() {
        orders.createOrder(form(false));
        fixture.jdbc.update("UPDATE `order` SET status=4 WHERE id=901");
        UserContext.setUser(999L);
        assertThrows(com.hmall.common.exception.BizIllegalException.class, () -> orders.commentOrder(901L));
        assertEquals(4, fixture.count("SELECT status FROM `order` WHERE id=901"));
    }
    @Test void listTriggeredTimeoutUsesTransactionalCancellation() {
        orders.createOrder(form(false));
        fixture.jdbc.update("UPDATE `order` SET create_time=DATE_SUB(NOW(),INTERVAL 40 MINUTE),user_deleted=0 WHERE id=901");
        orders.queryUserOrderPage(20L, 1, 10, null);
        assertEquals(5, fixture.count("SELECT status FROM `order` WHERE id=901"));
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM inventory_recovery_task WHERE status='PENDING'"));
    }
    @Test void shipmentCannotOverwriteCommittedRefundAndMakeReturnedStockShippable() throws Exception {
        orders.createOrder(form(false)); fixture.jdbc.update("UPDATE `order` SET status=2,pay_time=NOW() WHERE id=901");
        var readPaid = new CountDownLatch(1); var continueShip = new CountDownLatch(1); var reads = new AtomicInteger();
        doAnswer(invocation -> {
            Order snapshot = (Order) invocation.callRealMethod();
            if (Thread.currentThread().getName().equals("inventory-test-ship") && reads.incrementAndGet() == 2) {
                readPaid.countDown();
                if (!continueShip.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Test barrier timeout");
            }
            return snapshot;
        }).when(target).getById(901L);
        ExecutorService executor = Executors.newSingleThreadExecutor(r -> new Thread(r, "inventory-test-ship"));
        Future<Throwable> shipment = executor.submit(() -> {
            UserContext.setUser(7L);
            try { orders.shipOrder(901L, null); return null; }
            catch (Throwable error) { return error; }
            finally { UserContext.removeUser(); }
        });
        try {
            assertTrue(readPaid.await(10, TimeUnit.SECONDS));
            orders.applyRefund(901L); continueShip.countDown();
            assertTrue(shipment.get(10, TimeUnit.SECONDS) instanceof com.hmall.common.exception.BizIllegalException);
            assertEquals(5, fixture.count("SELECT status FROM `order` WHERE id=901"));
            assertEquals(1, fixture.count("SELECT COUNT(*) FROM `order` WHERE id=901 AND consign_time IS NULL"));
            assertEquals(1, fixture.count("SELECT COUNT(*) FROM inventory_recovery_task WHERE status='PENDING'"));
        } finally { continueShip.countDown(); executor.shutdownNow(); executor.awaitTermination(10, TimeUnit.SECONDS); }
    }
}
