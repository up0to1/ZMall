package com.hmall.trade.listener;

import com.hmall.common.constants.MqConstants;
import com.hmall.common.utils.RabbitMqHelper;
import com.hmall.trade.service.IOrderService;
import lombok.RequiredArgsConstructor;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class SeckillTimeoutListener {
    private final IOrderService orders;
    private final RabbitMqHelper messages;

    @RabbitListener(queues = MqConstants.SECKILL_ORDER_TIMEOUT_QUEUE,
            autoStartup = "${zmall.seckill-order-events.enabled:${spring.rabbitmq.listener.simple.auto-startup:true}}")
    public void reconcile(Long orderId) {
        if (!orders.reconcileSeckillTimeout(orderId)) {
            messages.sendDelayMessageWithConfirm(MqConstants.DELAY_EXCHANGE_NAME,
                    MqConstants.SECKILL_ORDER_TIMEOUT_KEY, orderId, 60_000, 3);
        }
    }
}
