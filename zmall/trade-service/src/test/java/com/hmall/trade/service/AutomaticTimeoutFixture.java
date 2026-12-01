package com.hmall.trade.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.hmall.api.client.*;
import com.hmall.common.utils.RabbitMqHelper;
import com.hmall.trade.domain.po.Order;
import com.hmall.trade.listener.OrderDelayMessageListener;
import com.hmall.trade.mapper.*;
import com.hmall.trade.schedule.ScheduledTasks;
import com.hmall.trade.service.impl.OrderServiceImpl;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

/** Executes real automatic-entry/query/service methods; persistence and terminal writes are boundaries. */
public final class AutomaticTimeoutFixture {
    public final PayClient payments = mock(PayClient.class);
    public final RabbitMqHelper timeouts = mock(RabbitMqHelper.class);
    public final AtomicInteger status = new AtomicInteger(1);
    public final AtomicInteger cancellations = new AtomicInteger();
    public final AtomicInteger paid = new AtomicInteger();
    public final AtomicInteger commits = new AtomicInteger();
    public final OrderServiceImpl target;
    public final IOrderService orders;
    public final OrderMapper mapper;
    public int orderType = 1;

    @SuppressWarnings("unchecked")
    public AutomaticTimeoutFixture() {
        MapperBuilderAssistant builder = new MapperBuilderAssistant(new MybatisConfiguration(), "timeout-fixture");
        builder.setCurrentNamespace(OrderMapper.class.getName());
        TableInfoHelper.initTableInfo(builder, Order.class);
        mapper = mock(OrderMapper.class, invocation -> {
            switch (invocation.getMethod().getName()) {
                case "selectById": return snapshot();
                case "selectList": return status.get() == 1 ? List.of(snapshot()) : Collections.emptyList();
                case "selectPage":
                    IPage<Order> page = invocation.getArgument(0);
                    page.setRecords(List.of(snapshot())); page.setTotal(1); return page;
                default: return RETURNS_DEFAULTS.answer(invocation);
            }
        });
        IOrderDetailService details = mock(IOrderDetailService.class);
        LambdaQueryChainWrapper<?> detailQuery = mock(LambdaQueryChainWrapper.class, RETURNS_SELF);
        doReturn(detailQuery).when(details).lambdaQuery();
        when(detailQuery.list()).thenReturn(Collections.emptyList());
        target = spy(new OrderServiceImpl(mock(ItemClient.class), mock(UserClient.class), details,
                mock(RabbitMqHelper.class), mock(UserCouponMapper.class), mock(CouponMapper.class),
                mock(SeckillItemMapper.class), mock(SeckillCouponMapper.class), mock(ICouponService.class),
                mock(IOrderLogisticsService.class), mock(StringRedisTemplate.class)));
        ReflectionTestUtils.setField(target, "baseMapper", mapper);
        ReflectionTestUtils.setField(target, "entityClass", Order.class);
        ReflectionTestUtils.setField(target, "payClient", payments);
        doAnswer(invocation -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive(), "cancellation must run through the transactional service proxy");
            if (status.compareAndSet(1, 5)) cancellations.incrementAndGet(); return null;
        }).when(target).cancelOrder(900L);
        doAnswer(invocation -> {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive(), "payment reconciliation must run through the transactional service proxy");
            if (status.compareAndSet(1, orderType == 2 ? 4 : 2)) paid.incrementAndGet(); return null;
        }).when(target).markOrderPaySuccess(900L);
        AbstractPlatformTransactionManager transactions = new AbstractPlatformTransactionManager() {
            @Override protected Object doGetTransaction() { return new Object(); }
            @Override protected void doBegin(Object transaction, TransactionDefinition definition) { }
            @Override protected void doCommit(DefaultTransactionStatus transaction) { commits.incrementAndGet(); }
            @Override protected void doRollback(DefaultTransactionStatus transaction) { }
        };
        ProxyFactory factory = new ProxyFactory(target);
        factory.addAdvice(new TransactionInterceptor(transactions, new AnnotationTransactionAttributeSource()));
        orders = (IOrderService) factory.getProxy();
        ObjectProvider<IOrderService> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(orders);
        ReflectionTestUtils.setField(target, "transactionalOrders", provider);
    }

    private Order snapshot() {
        return new Order().setId(900L).setUserId(41L).setStatus(status.get()).setOrderType(orderType)
                .setUserDeleted(0).setTotalFee(1200).setPaymentType(3)
                .setCreateTime(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(40));
    }

    public OrderDelayMessageListener listener(PayClient client) {
        ReflectionTestUtils.setField(target, "payClient", client);
        return new OrderDelayMessageListener(orders, timeouts);
    }

    public void enter(String entry) {
        ScheduledTasks scheduled = new ScheduledTasks(mapper, orders, mock(CouponMapper.class), mock(SeckillItemMapper.class),
                mock(SeckillCouponMapper.class), mock(ISeckillService.class), mock(StringRedisTemplate.class));
        switch (entry) {
            case "scheduled-item": scheduled.cancelTimeoutOrders(); break;
            case "scheduled-coupon": orderType = 2; scheduled.cancelTimeoutCouponOrders(); break;
            case "scheduled-seckill": orderType = 3; scheduled.cancelTimeoutSeckillOrders(); break;
            case "list-sku": target.queryUserOrderPage(41L, 1, 5, null); break;
            case "list-legacy": target.queryUserOrderPage(41L, 1, 5, null); break;
            default: throw new IllegalArgumentException(entry);
        }
    }
}
