package com.hmall.trade.controller;

import com.hmall.common.exception.BadRequestException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Internal user-data erasure. The gateway rejects all /orders/internal/** requests from clients. */
@RestController
@RequestMapping("/orders/internal/users")
@RequiredArgsConstructor
public class AccountErasureController {
    private static final long ANONYMOUS_USER_ID = 0L;
    private final JdbcTemplate jdbcTemplate;

    @GetMapping("/{userId}/erasure-check")
    public void check(@PathVariable Long userId) {
        requireNoInFlightOrders(userId);
    }

    @PostMapping("/{userId}/erase")
    @Transactional(rollbackFor = Exception.class)
    public void erase(@PathVariable Long userId) {
        requireNoInFlightOrders(userId);
        // Keep shipping facts, but erase recipient identity, exact destination and tracking data.
        jdbcTemplate.update("UPDATE order_logistics l JOIN `order` o ON o.id=l.order_id "
                + "SET l.contact='已注销用户', l.mobile='', l.province='', l.city='', l.town='', l.street='', "
                + "l.destination_country='', "
                + "l.logistics_number='', l.tracking_url=NULL WHERE o.user_id=?", userId);
        jdbcTemplate.update("DELETE FROM user_coupon WHERE user_id=?", userId);
        // These durable retry records are user-specific operational state, not financial history.
        jdbcTemplate.update("DELETE FROM checkout_request WHERE user_id=?", userId);
        jdbcTemplate.update("DELETE FROM checkout_attempt_fence WHERE user_id=?", userId);
        jdbcTemplate.update("UPDATE order_package_event SET actor_id=0,detail=NULL WHERE actor_type='BUYER' AND actor_id=?", userId);
        jdbcTemplate.update("UPDATE order_dispute_step s JOIN order_dispute d ON d.id=s.dispute_id "
                + "SET s.note='已注销用户',s.actor_id=IF(s.actor_type='BUYER',0,s.actor_id) WHERE d.buyer_id=?", userId);
        jdbcTemplate.update("UPDATE order_dispute SET buyer_id=0,description='已注销用户',evidence=NULL,resolution=NULL "
                + "WHERE buyer_id=?", userId);
        jdbcTemplate.update("UPDATE `order` SET user_id=? WHERE user_id=?", ANONYMOUS_USER_ID, userId);
    }

    private void requireNoInFlightOrders(Long userId) {
        if (userId == null || userId <= 0) throw new BadRequestException("用户ID无效");
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM `order` "
                + "WHERE user_id=? AND status IN (1,2,3,7)", Integer.class, userId);
        if (count != null && count > 0) {
            throw new BadRequestException("用户存在未完成订单或售后订单，请处理完毕后再删除账号");
        }
    }
}
