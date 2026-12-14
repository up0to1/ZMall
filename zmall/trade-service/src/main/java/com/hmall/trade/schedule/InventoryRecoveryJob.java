package com.hmall.trade.schedule;

import com.hmall.trade.service.InventoryRecoveryService;
import com.hmall.trade.service.ReturnCaseInventoryReconciler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
public class InventoryRecoveryJob {
    private final InventoryRecoveryService recovery;
    private final ReturnCaseInventoryReconciler returnCases;
    public InventoryRecoveryJob(InventoryRecoveryService recovery, ReturnCaseInventoryReconciler returnCases) {
        this.recovery = recovery;
        this.returnCases = returnCases;
    }

    @Scheduled(fixedDelayString = "${mallwork.inventory.retry-delay-ms:20000}")
    public void retry() {
        try { returnCases.reconcilePending(10); }
        catch (RuntimeException error) { log.warn("回寄库存核验暂不可用: {}", error.getClass().getSimpleName()); }
        try { recovery.retryPending(10); }
        catch (RuntimeException error) { log.warn("库存补偿队列暂不可用，等待下次重试: {}", error.getClass().getSimpleName()); }
    }
}
