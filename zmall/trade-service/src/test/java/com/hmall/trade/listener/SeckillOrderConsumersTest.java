package com.hmall.trade.listener;

import com.hmall.api.dto.SeckillCouponMessage;
import com.hmall.common.constants.MqConstants;
import com.hmall.common.utils.RabbitMqHelper;
import com.hmall.trade.config.RabbitMQConfig;
import com.hmall.trade.domain.dto.SeckillOrderMessage;
import com.hmall.trade.service.IOrderService;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.Mockito.*;

class SeckillOrderConsumersTest {
    @Test
    void seckillOrdersCanRunWhileDelayedAndOtherConsumersStayPaused() throws Exception {
        var item = SeckillOrderListener.class.getMethod("listenSeckillOrder", SeckillOrderMessage.class)
                .getAnnotation(RabbitListener.class);
        var coupon = SeckillCouponOrderListener.class.getMethod("listenSeckillCouponOrder", SeckillCouponMessage.class)
                .getAnnotation(RabbitListener.class);
        var timeout = SeckillTimeoutListener.class.getMethod("reconcile", Long.class)
                .getAnnotation(RabbitListener.class);
        for (var consumer : new RabbitListener[]{item, coupon, timeout}) {
            var environment = new MockEnvironment();
            assertEquals("true", environment.resolveRequiredPlaceholders(consumer.autoStartup()));
            environment.setProperty("spring.rabbitmq.listener.simple.auto-startup", "false");
            assertEquals("false", environment.resolveRequiredPlaceholders(consumer.autoStartup()));
            environment.setProperty("zmall.seckill-order-events.enabled", "true");
            assertEquals("true", environment.resolveRequiredPlaceholders(consumer.autoStartup()));
            environment.setProperty("zmall.seckill-order-events.enabled", "false");
            environment.setProperty("spring.rabbitmq.listener.simple.auto-startup", "true");
            assertEquals("false", environment.resolveRequiredPlaceholders(consumer.autoStartup()));
        }
    }

    @Test
    void seckillTimeoutRetriesUnknownPaymentWithoutReplayingTheHistoricalQueue() {
        RabbitMQConfig config = new RabbitMQConfig();
        assertNotEquals(config.delayOrderBinding().getRoutingKey(), config.seckillOrderTimeoutBinding().getRoutingKey());
        assertNotEquals(config.delayOrderBinding().getDestination(), config.seckillOrderTimeoutBinding().getDestination());
        IOrderService orders = mock(IOrderService.class);
        RabbitMqHelper messages = mock(RabbitMqHelper.class);
        when(orders.reconcileSeckillTimeout(900L)).thenReturn(false, true);
        SeckillTimeoutListener listener = new SeckillTimeoutListener(orders, messages);

        listener.reconcile(900L);
        listener.reconcile(900L);

        verify(messages, times(1)).sendDelayMessageWithConfirm(MqConstants.DELAY_EXCHANGE_NAME,
                MqConstants.SECKILL_ORDER_TIMEOUT_KEY, 900L, 60_000, 3);
        verifyNoMoreInteractions(messages);
    }
}
