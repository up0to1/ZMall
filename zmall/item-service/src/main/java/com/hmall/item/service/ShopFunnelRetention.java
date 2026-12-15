package com.hmall.item.service;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class ShopFunnelRetention {
    private final JdbcTemplate jdbc;

    @Scheduled(fixedDelay = 600000, initialDelay = 60000)
    public void expire() {
        jdbc.update("DELETE FROM shop_funnel WHERE view_day < CURRENT_DATE - INTERVAL 29 DAY LIMIT 10000");
    }
}
