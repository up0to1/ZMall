package com.hmall.api.client.fallback;

import com.hmall.api.client.PayClient;
import com.hmall.api.dto.PayOrderDTO;
import com.hmall.common.exception.CommonException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.openfeign.FallbackFactory;

@Slf4j
public class PayClientFallbackFactory implements FallbackFactory<PayClient> {
    @Override
    public PayClient create(Throwable cause) {
        return new PayClient() {
            @Override
            public PayOrderDTO queryPayOrderByBizOrderNo(Long id) {
                log.error("远程调用PayClient#queryPayOrderByBizOrderNo方法出现异常，参数：{}", id, cause);
                throw new CommonException("支付服务不可用，支付状态未确认", cause, 503);
            }

            @Override
            public Integer closeForOrderTimeout(long id, long userId, int amount) {
                throw new CommonException("支付服务不可用，关单状态未确认", cause, 503);
            }

            @Override
            public void eraseUserPaymentData(Long userId) {
                log.error("远程调用PayClient#eraseUserPaymentData方法出现异常，参数：{}", userId, cause);
                throw new CommonException("支付服务不可用，无法完成用户数据匿名化", cause, 503);
            }

            @Override
            public void checkUserPaymentErasure(Long userId) {
                log.error("远程调用PayClient#checkUserPaymentErasure方法出现异常，参数：{}", userId, cause);
                throw new CommonException("支付服务不可用，无法核验用户支付", cause, 503);
            }
        };
    }
}
