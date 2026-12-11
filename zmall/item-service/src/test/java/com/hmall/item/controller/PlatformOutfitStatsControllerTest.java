package com.hmall.item.controller;

import com.hmall.common.enums.UserRole;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.common.utils.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PlatformOutfitStatsControllerTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PlatformOutfitStatsController controller = new PlatformOutfitStatsController(jdbc);
    private final LocalDate today = LocalDate.now();
    private static final String AUTH = "SELECT id FROM `hm-user`.`user` WHERE id=? AND role=? AND status=1";

    @AfterEach
    void clearIdentity() {
        UserContext.removeUser();
    }

    @Test
    void rejectsAnonymousAndNonPlatformAuthorityBeforeReadingRecords() {
        assertThrows(ForbiddenException.class, () -> controller.stats(today, today));
        verifyNoInteractions(jdbc);
        UserContext.setUser(42L);
        when(jdbc.queryForList(AUTH, Long.class, 42L, UserRole.PLATFORM_ADMIN)).thenReturn(List.of());
        assertThrows(ForbiddenException.class, () -> controller.stats(today, today));
        verify(jdbc).queryForList(AUTH, Long.class, 42L, UserRole.PLATFORM_ADMIN);
        verifyNoMoreInteractions(jdbc);
    }

    @Test
    void checksDateBoundsAndReturnsOnlyCurrentAggregate() {
        UserContext.setUser(42L);
        when(jdbc.queryForList(AUTH, Long.class, 42L, UserRole.PLATFORM_ADMIN)).thenReturn(List.of(42L));
        assertThrows(BadRequestException.class, () -> controller.stats(today.minusDays(90), today));
        assertThrows(BadRequestException.class, () -> controller.stats(today, today.minusDays(1)));
        assertThrows(BadRequestException.class, () -> controller.stats(today, today.plusDays(1)));
        Map<String, Object> aggregate = Map.of("records", 5L, "accepted", 2L, "notAccepted", 1L,
                "unacted", 2L, "orderLinked", 1L, "distinctLinkedOrders", 1L, "paidRecords", 1L);
        when(jdbc.queryForMap(contains("COUNT(DISTINCT CASE WHEN accepted=1 THEN order_id END)"),
                eq(today.atStartOfDay()), eq(today.plusDays(1).atStartOfDay()))).thenReturn(aggregate);
        assertEquals(aggregate, controller.stats(today, today));
        verify(jdbc).queryForMap(contains("FROM ai_outfit_record WHERE created_at>=? AND created_at<?"),
                eq(today.atStartOfDay()), eq(today.plusDays(1).atStartOfDay()));
        verify(jdbc).queryForMap(contains("o.user_id=ai_outfit_record.user_id AND o.user_id>0 "
                        + "AND o.pay_time IS NOT NULL AND o.status IN (2,3,4,6,7,8)"),
                eq(today.atStartOfDay()), eq(today.plusDays(1).atStartOfDay()));
    }
}
