package com.hmall.user.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hmall.user.domain.po.AiCreditsAccount;
import com.hmall.user.mapper.AiCreditsAccountMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@Slf4j
@RequiredArgsConstructor
public class GiftBalanceReconciler {
    private final AiCreditsAccountMapper accountMapper;
    private final GiftBalanceProjection projection;

    /** Revisit idle accounts after expiry and recover missed writes after a service interruption. */
    @Scheduled(fixedDelayString = "${hm.credits.reconcile-delay-ms:300000}")
    public void reconcile() {
        long cursor = 0;
        while (true) {
            List<AiCreditsAccount> rows = accountMapper.selectList(new LambdaQueryWrapper<AiCreditsAccount>()
                    .select(AiCreditsAccount::getId, AiCreditsAccount::getUserId)
                    .gt(AiCreditsAccount::getId, cursor).orderByAsc(AiCreditsAccount::getId).last("LIMIT 200"));
            if (rows.isEmpty()) {
                return;
            }
            for (AiCreditsAccount row : rows) {
                try {
                    projection.refresh(row.getUserId());
                } catch (RuntimeException ex) {
                    log.warn("Gift balance reconciliation failed for user {}", row.getUserId(), ex);
                }
            }
            cursor = rows.get(rows.size() - 1).getId();
        }
    }
}
