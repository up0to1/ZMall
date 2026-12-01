package com.hmall.user.recommendation;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class RecommendationEventRelay {
    private final RecommendationEventProducer producer;
    public RecommendationEventRelay(RecommendationEventProducer producer) { this.producer = producer; }

    @Scheduled(fixedDelay = 5000)
    public void tick() { producer.relay(); }
}
