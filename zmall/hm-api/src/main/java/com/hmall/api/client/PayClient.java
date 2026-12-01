package com.hmall.api.client;

import com.hmall.api.client.fallback.PayClientFallbackFactory;
import com.hmall.api.dto.PayOrderDTO;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

@FeignClient(value = "pay-service", fallbackFactory = PayClientFallbackFactory.class)
public interface PayClient {
    /**
     * 根据交易订单id查询支付单
     * @param id 业务订单id
     * @return 支付单信息
     */
    @GetMapping("/pay-orders/internal/biz/{id}")
    PayOrderDTO queryPayOrderByBizOrderNo(@PathVariable("id") Long id);

    /** Close an unpaid payment before trade releases inventory, or return the current payment status. */
    @PostMapping("/pay-orders/internal/biz/{id}/timeout-close")
    Integer closeForOrderTimeout(@PathVariable("id") long id, @RequestParam("userId") long userId,
                                 @RequestParam("amount") int amount);

    /** Preserves payment facts while removing their account linkage and payment metadata. */
    @GetMapping("/pay-orders/internal/users/{userId}/erasure-check")
    void checkUserPaymentErasure(@PathVariable("userId") Long userId);

    @PostMapping("/pay-orders/internal/users/{userId}/erase")
    void eraseUserPaymentData(@PathVariable("userId") Long userId);
}
