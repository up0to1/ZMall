package com.hmall.item.controller;

import com.hmall.common.exception.UnauthorizedException;
import com.hmall.common.utils.UserContext;
import com.hmall.item.domain.dto.MerchantCategoryCount;
import com.hmall.item.mapper.ItemMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/items/admin/stats")
@RequiredArgsConstructor
public class MerchantCatalogStatsController {
    private final ItemMapper items;

    @GetMapping("/category-distribution")
    public List<MerchantCategoryCount> categoryDistribution() {
        Long merchantId = UserContext.getUser();
        if (merchantId == null || merchantId <= 0) {
            throw new UnauthorizedException("缺少商家身份");
        }
        return items.countMerchantItemsByCategory(merchantId);
    }
}
