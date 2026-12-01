package com.hmall.trade.controller;

import com.hmall.common.exception.ForbiddenException;
import com.hmall.common.utils.UserContext;
import com.hmall.trade.mapper.OrderMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Used by social-service for fan statistics. The gateway blocks external access. */
@RestController
@RequestMapping("/orders/internal/shop-activity")
@RequiredArgsConstructor
public class ShopActivityInternalController {
    private final OrderMapper orderMapper;

    @GetMapping("/recent-paid-buyers")
    public List<Long> recentPaidBuyers() {
        Long merchantId = UserContext.getUser();
        if (merchantId == null || merchantId <= 0) {
            throw new ForbiddenException("缺少商家身份");
        }
        return orderMapper.recentPaidBuyers(merchantId);
    }
}
