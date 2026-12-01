package com.hmall.api.client.fallback;

import com.hmall.api.client.UserClient;
import com.hmall.api.dto.AddressDTO;
import com.hmall.api.dto.DeductMoneyDTO;
import com.hmall.api.dto.WalletDebitEvidenceDTO;
import com.hmall.api.dto.WalletRefundDTO;
import com.hmall.common.exception.BizIllegalException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.openfeign.FallbackFactory;

@Slf4j
public class UserClientFallbackFactory implements FallbackFactory<UserClient> {

    @Override
    public UserClient create(Throwable cause) {
        return new UserClient() {
            @Override
            public void deductMoney(DeductMoneyDTO dto) {
                log.error("远程调用UserClient#deductMoney方法出现异常，payOrderId={}，amount={}，causeType={}",
                        dto == null ? null : dto.getPayOrderId(), dto == null ? null : dto.getAmount(),
                        cause == null ? null : cause.getClass().getSimpleName());
                throw new BizIllegalException("用户服务不可用，扣款失败", cause);
            }

            @Override
            public void refundMoney(WalletRefundDTO refund) {
                log.error("远程调用UserClient#refundMoney方法出现异常，userId={}，payOrderId={}，causeType={}",
                        refund == null ? null : refund.getUserId(),
                        refund == null ? null : refund.getPayOrderId(),
                        cause == null ? null : cause.getClass().getSimpleName());
                throw new BizIllegalException("用户服务不可用，退款失败", cause);
            }

            @Override
            public WalletDebitEvidenceDTO queryDebitEvidence(Long payOrderId, Long userId, Integer amount) {
                log.error("远程调用UserClient#queryDebitEvidence方法失败，payOrderId={}，causeType={}",
                        payOrderId, cause == null ? null : cause.getClass().getSimpleName());
                throw new BizIllegalException("用户扣款流水暂不可查证", cause);
            }

            @Override
            public AddressDTO findAddressById(Long id) {
                log.error("远程调用UserClient#findAddressById方法出现异常，id={}", id, cause);
                return null;
            }

            @Override
            public String queryUserGender(Long id) {
                // 埋点辅助查询，失败时返回 null 兜底，不阻塞主业务流程
                log.warn("远程调用UserClient#queryUserGender方法出现异常，id={}，userGender 返回 null 兜底", id, cause);
                return null;
            }
        };
    }
}
