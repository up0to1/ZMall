package com.hmall.trade.schedule;

import com.hmall.trade.service.InventoryRecoveryService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
public class InventoryRecoveryJob {
    private final InventoryRecoveryService recovery;
    public InventoryRecoveryJob(InventoryRecoveryService recovery) { this.recovery = recovery; }

    @Scheduled(fixedDelayString = "${mallwork.inventory.retry-delay-ms:20000}")
    public void retry() {
        try { recovery.retryPending(10); }
        catch (RuntimeException error) { log.warn("库存补偿队列暂不可用，等待下次重试: {}", error.getClass().getSimpleName()); }
    }
}
