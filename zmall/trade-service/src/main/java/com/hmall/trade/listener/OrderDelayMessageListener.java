package com.hmall.trade.listener;

import com.hmall.common.constants.MqConstants;
import com.hmall.common.utils.RabbitMqHelper;
import com.hmall.trade.service.IOrderService;
import lombok.RequiredArgsConstructor;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class OrderDelayMessageListener {
    private final IOrderService orderService;
    private final RabbitMqHelper messages;

    @RabbitListener(queues = MqConstants.DELAY_ORDER_QUEUE_NAME,
            autoStartup = "${zmall.order-timeout-events.enabled:${spring.rabbitmq.listener.simple.auto-startup:true}}")
    public void listenOrderDelayMessage(Long orderId){
        if (!orderService.reconcileDelayedOrder(orderId)) {
            messages.sendConfirmedDelay(MqConstants.DELAY_EXCHANGE_NAME,
                    MqConstants.DELAY_ORDER_KEY, orderId, 60_000);
        }
    }
}
