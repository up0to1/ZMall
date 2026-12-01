package com.hmall.pay.controller;

import com.hmall.common.exception.BadRequestException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Internal erasure hooks keep payment facts while unlinking a deleted account. */
@RestController
@RequestMapping("/pay-orders/internal/users")
@RequiredArgsConstructor
public class AccountErasureController {
    private static final long ANONYMOUS_USER_ID = 0L;
    private final JdbcTemplate jdbcTemplate;

    @GetMapping("/{userId}/erasure-check")
    public void check(@PathVariable Long userId) {
        requireNoPendingPayments(userId);
    }

    @PostMapping("/{userId}/erase")
    @Transactional(rollbackFor = Exception.class)
    public void erase(@PathVariable Long userId) {
        requireNoPendingPayments(userId);
        jdbcTemplate.update("UPDATE pay_order SET biz_user_id=?, creater=?, updater=?, expand_json=NULL, "
                        + "result_msg=NULL, qr_code_url=NULL WHERE biz_user_id=?",
                ANONYMOUS_USER_ID, ANONYMOUS_USER_ID, ANONYMOUS_USER_ID, userId);
    }

    private void requireNoPendingPayments(Long userId) {
        if (userId == null || userId <= 0) throw new BadRequestException("用户ID无效");
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM pay_order "
                        + "WHERE biz_user_id=? AND status IN (0,1,4,5) AND (is_delete IS NULL OR is_delete=0)",
                Integer.class, userId);
        if (count != null && count > 0) {
            throw new BadRequestException("用户存在未完成或结果未知的支付单，请先完成对账后再删除账号");
        }
    }
}
