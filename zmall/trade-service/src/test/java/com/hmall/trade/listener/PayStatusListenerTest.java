package com.hmall.trade.listener;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PayStatusListenerTest {
    @Test
    void paymentConsumerCanBeEnabledIndependentlyOfHistoricalQueueConsumers() throws Exception {
        var listener = PayStatusListener.class.getMethod("listenPaySuccess", Long.class).getAnnotation(RabbitListener.class);
        var environment = new MockEnvironment();

        assertEquals("true", environment.resolveRequiredPlaceholders(listener.autoStartup()));
        environment.setProperty("spring.rabbitmq.listener.simple.auto-startup", "false");
        assertEquals("false", environment.resolveRequiredPlaceholders(listener.autoStartup()));
        environment.setProperty("zmall.payment-events.enabled", "true");
        assertEquals("true", environment.resolveRequiredPlaceholders(listener.autoStartup()));
    }
}
