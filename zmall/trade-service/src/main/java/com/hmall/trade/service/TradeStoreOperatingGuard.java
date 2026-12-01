package com.hmall.trade.service;

import com.hmall.api.client.ShopGovernanceClient;
import com.hmall.api.dto.ShopGovernanceDTO;
import com.hmall.common.exception.CommonException;
import com.hmall.common.exception.ForbiddenException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@RequiredArgsConstructor
public class TradeStoreOperatingGuard {
    private final ShopGovernanceClient stores;
    private final JdbcTemplate jdbc;

    public void requireActive(Long merchantId) {
        ShopGovernanceDTO state;
        try {
            state = stores.status(merchantId);
        } catch (Exception unavailable) {
            throw new CommonException("店铺经营状态暂不可核验，请稍后重试", 503);
        }
        if (state == null || merchantId == null || !merchantId.equals(state.getMerchantId()) || !state.isActive()) {
            throw new ForbiddenException("店铺当前不接受新订单或新增经营");
        }
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("经营写入必须在事务中核验店铺");
        }
        var current = jdbc.queryForList("SELECT state FROM `hm-social`.shop_governance WHERE merchant_id=? FOR SHARE",
                String.class, merchantId);
        if (current.size() != 1 || !"ACTIVE".equals(current.get(0))) {
            throw new ForbiddenException("店铺当前不接受新订单或新增经营");
        }
    }
}
