package com.hmall.item.controller;

import com.hmall.common.enums.UserRole;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.common.utils.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Map;

/** Aggregate only; no outfits, identifiers, images or feedback content are returned. */
@RestController
@RequiredArgsConstructor
@RequestMapping("/items/internal/platform-outfit-stats")
public class PlatformOutfitStatsController {
    private final JdbcTemplate jdbc;

    @GetMapping
    public Map<String, Object> stats(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate start,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate end) {
        Long actor = UserContext.getUser();
        if (actor == null || actor <= 0 || jdbc.queryForList(
                "SELECT id FROM `hm-user`.`user` WHERE id=? AND role=? AND status=1",
                Long.class, actor, UserRole.PLATFORM_ADMIN).size() != 1) {
            throw new ForbiddenException("需要有效的平台管理员权限");
        }
        if (start.isAfter(end) || ChronoUnit.DAYS.between(start, end) >= 90 || end.isAfter(LocalDate.now())) {
            throw new BadRequestException("日期范围无效（最多90天）");
        }
        // Cohort = currently retained records created during the requested range.
        // order_id is a current association, not an order payment or event timestamp.
        return jdbc.queryForMap("SELECT COUNT(*) AS records, "
                        + "COUNT(CASE WHEN accepted=1 THEN 1 END) AS accepted, "
                        + "COUNT(CASE WHEN accepted=0 THEN 1 END) AS notAccepted, "
                        + "COUNT(CASE WHEN accepted=2 THEN 1 END) AS unacted, "
                        + "COUNT(CASE WHEN accepted=1 AND order_id IS NOT NULL THEN 1 END) AS orderLinked, "
                        + "COUNT(DISTINCT CASE WHEN accepted=1 THEN order_id END) AS distinctLinkedOrders, "
                        + "COUNT(CASE WHEN accepted=1 AND order_id IS NOT NULL AND EXISTS ("
                        + "SELECT 1 FROM `hm-trade`.`order` o WHERE o.id=ai_outfit_record.order_id "
                        + "AND o.user_id=ai_outfit_record.user_id AND o.user_id>0 "
                        + "AND o.pay_time IS NOT NULL AND o.status IN (2,3,4,6,7,8)) THEN 1 END) AS paidRecords "
                        + "FROM ai_outfit_record WHERE created_at>=? AND created_at<?",
                start.atStartOfDay(), end.plusDays(1).atStartOfDay());
    }
}
