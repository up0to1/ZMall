package com.hmall.item.listener;

import com.hmall.api.dto.AiModelResultMessage;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AiModelResultListenerTest {
    @Test
    void modelResultsCanRunWhileOtherConsumersStayPaused() throws Exception {
        var listener = AiModelResultListener.class.getMethod("listenModelResult", AiModelResultMessage.class)
                .getAnnotation(RabbitListener.class);
        var environment = new MockEnvironment();

        assertEquals("true", environment.resolveRequiredPlaceholders(listener.autoStartup()));
        environment.setProperty("spring.rabbitmq.listener.simple.auto-startup", "false");
        assertEquals("false", environment.resolveRequiredPlaceholders(listener.autoStartup()));
        environment.setProperty("zmall.ai-model-results.enabled", "true");
        assertEquals("true", environment.resolveRequiredPlaceholders(listener.autoStartup()));
        environment.setProperty("zmall.ai-model-results.enabled", "false");
        environment.setProperty("spring.rabbitmq.listener.simple.auto-startup", "true");
        assertEquals("false", environment.resolveRequiredPlaceholders(listener.autoStartup()));
    }
}
