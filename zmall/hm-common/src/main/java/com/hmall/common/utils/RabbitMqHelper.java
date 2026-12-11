package com.hmall.common.utils;

import cn.hutool.core.lang.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.util.concurrent.ListenableFutureCallback;

@Slf4j
@RequiredArgsConstructor
public class RabbitMqHelper {

    private final RabbitTemplate rabbitTemplate;

    public void sendMessage(String exchange, String routingKey, Object msg){
        log.debug("准备发送消息，exchange:{}, routingKey:{}, msg:{}", exchange, routingKey, msg);
        rabbitTemplate.convertAndSend(exchange, routingKey, msg);
    }

    public void sendDelayMessage(String exchange, String routingKey, Object msg, int delay){
        rabbitTemplate.convertAndSend(exchange, routingKey, msg, message -> {
            message.getMessageProperties().setDelay(delay);
            return message;
        });
    }

    public void sendMessageWithConfirm(String exchange, String routingKey, Object msg, int maxRetries){
        doSendWithConfirm(exchange, routingKey, msg, null, maxRetries, 0);
    }

    public void sendDelayMessageWithConfirm(String exchange, String routingKey, Object msg, int delay, int maxRetries){
        doSendWithConfirm(exchange, routingKey, msg, delay, maxRetries, 0);
    }

    /** A listener may ACK the original only after RabbitMQ has accepted its delayed replacement. */
    public void sendConfirmedDelay(String exchange, String key, Object payload, int delay) {
        CorrelationData receipt = new CorrelationData();
        rabbitTemplate.convertAndSend(exchange, key, payload, message -> {
            message.getMessageProperties().setDelay(delay);
            return message;
        }, receipt);
        try {
            if (!receipt.getFuture().get(5, java.util.concurrent.TimeUnit.SECONDS).isAck()) {
                throw new IllegalStateException("RabbitMQ 拒绝延迟消息");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待延迟消息确认被中断", interrupted);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException uncertain) {
            throw new IllegalStateException("延迟消息尚未确认", uncertain);
        }
    }

    /** Durable outbox relay: a broker ACK alone does not prove a route exists. */
    public void sendConfirmed(String exchange, String key, Object payload) {
        CorrelationData receipt = new CorrelationData(UUID.randomUUID().toString(true));
        rabbitTemplate.convertAndSend(exchange, key, payload, message -> {
            message.getMessageProperties().setDeliveryMode(org.springframework.amqp.core.MessageDeliveryMode.PERSISTENT);
            return message;
        }, receipt);
        try {
            if (!receipt.getFuture().get(5, java.util.concurrent.TimeUnit.SECONDS).isAck()
                    || receipt.getReturned() != null) {
                throw new IllegalStateException("RabbitMQ 消息未确认路由");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待商品消息确认被中断", interrupted);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException uncertain) {
            throw new IllegalStateException("商品消息尚未确认", uncertain);
        }
    }

    private void doSendWithConfirm(String exchange, String routingKey, Object msg, Integer delay, int maxRetries, int retryCount) {
        String msgId = UUID.randomUUID().toString(true);
        log.debug("准备发送消息，exchange:{}, routingKey:{}, msgId:{}, msg:{}", exchange, routingKey, msgId, msg);
        CorrelationData cd = new CorrelationData(msgId);
        cd.getFuture().addCallback(new ListenableFutureCallback<>() {
            @Override
            public void onFailure(Throwable ex) {
                log.error("消息发送异常，msgId:{}, exchange:{}, routingKey:{}", msgId, exchange, routingKey, ex);
            }
            @Override
            public void onSuccess(CorrelationData.Confirm result) {
                if (result.isAck()) {
                    log.debug("消息发送成功，msgId:{}", msgId);
                } else {
                    log.warn("消息发送失败，收到NACK，msgId:{}，当前重试次数：{}", msgId, retryCount);
                    if (retryCount >= maxRetries) {
                        log.error("消息发送重试次数耗尽，msgId:{}，exchange:{}, routingKey:{}", msgId, exchange, routingKey);
                        return;
                    }
                    try {
                        Thread.sleep(500L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    doSendWithConfirm(exchange, routingKey, msg, delay, maxRetries, retryCount + 1);
                }
            }
        });
        if (delay != null) {
            rabbitTemplate.convertAndSend(exchange, routingKey, msg, message -> {
                message.getMessageProperties().setDelay(delay);
                return message;
            }, cd);
        } else {
            rabbitTemplate.convertAndSend(exchange, routingKey, msg, cd);
        }
    }
}
