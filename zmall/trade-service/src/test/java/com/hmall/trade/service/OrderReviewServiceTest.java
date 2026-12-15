package com.hmall.trade.service;

import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.hmall.api.client.SocialClient;
import com.hmall.api.dto.CommentCreateDTO;
import com.hmall.api.dto.ReviewReceiptDTO;
import com.hmall.api.dto.VerifiedReviewDTO;
import com.hmall.common.utils.UserContext;
import com.hmall.trade.domain.po.Order;
import com.hmall.trade.domain.po.OrderDetail;
import com.hmall.trade.mapper.OrderMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OrderReviewServiceTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final OrderMapper mapper = mock(OrderMapper.class);
    private final IOrderDetailService details = mock(IOrderDetailService.class);
    private final SocialClient social = mock(SocialClient.class);
    private final OrderReviewService reviews = new OrderReviewService(jdbc, mapper, details, social);
    private final Order parent = new Order().setId(1L).setUserId(10L).setOrderType(1).setStatus(4)
            .setPayTime(LocalDateTime.now()).setEndTime(LocalDateTime.now());
    private final OrderDetail first = new OrderDetail().setId(101L).setItemId(21L).setSkuId(31L)
            .setMerchantId(7L).setNum(1).setName("衬衣 / 白 M");
    private final OrderDetail second = new OrderDetail().setId(102L).setItemId(21L).setSkuId(32L)
            .setMerchantId(7L).setNum(1).setName("衬衣 / 黑 L");

    @AfterEach void clear() { UserContext.removeUser(); }

    @Test void eligibilityUsesReceivedUnrefundedPackageRatherThanOtherPackageState() {
        parent.setStatus(3).setEndTime(null);
        assertTrue(OrderReviewService.eligible(parent, first, Map.of(7L, true, 8L, false)));
        assertFalse(OrderReviewService.eligible(parent, first, Map.of(7L, false, 8L, true)));
        assertFalse(OrderReviewService.eligible(parent, first, Map.of()));
        parent.setStatus(4).setEndTime(LocalDateTime.now());
        assertTrue(OrderReviewService.eligible(parent, first, Map.of()));
        parent.setStatus(5);
        assertFalse(OrderReviewService.eligible(parent, first, Map.of(7L, true)));
        parent.setStatus(4).setPayTime(null);
        assertFalse(OrderReviewService.eligible(parent, first, Map.of()));
    }

    @Test void twoSkuLinesCompleteOnlyWhenBothHavePersistedReceipts() {
        setup();
        when(social.orderReviews(1L)).thenReturn(List.of(receipt(first)), List.of(receipt(first), receipt(second)));
        var partial = reviews.lines(1L);
        assertEquals("REVIEWED", partial.get(0).getState());
        assertEquals("AVAILABLE", partial.get(1).getState());
        verify(jdbc, never()).update(contains("SET status=6"), eq(1L));
        var all = reviews.lines(1L);
        assertTrue(all.stream().allMatch(row -> row.getState().equals("REVIEWED")));
        verify(jdbc).update(contains("SET status=6"), eq(1L));
    }

    @Test void followUpIsScopedToTheExactOriginalLine() {
        setup();
        var one = receipt(first);
        one.setCanFollowUp(true);
        when(social.orderReviews(1L)).thenReturn(List.of(one, receipt(second)));
        var lines = reviews.lines(1L);
        assertTrue(lines.get(0).isCanFollowUp());
        assertFalse(lines.get(1).isCanFollowUp());
    }

    @Test void partialRefundAmountKeepsReceivedLineAndDeletedSnapshotOmitsImage() {
        setup();
        first.setName("【衬衣】商品已删除").setImage("/uploads/items/deleted.jpg");
        when(jdbc.queryForList(contains("FROM order_store_package"), eq(1L)))
                .thenReturn(List.of(Map.of("merchant_id", 7L, "status", 4, "paid_amount", 100L, "refunded_amount", 40L)));
        when(social.orderReviews(1L)).thenReturn(List.of());
        var result = reviews.lines(1L);
        assertEquals("AVAILABLE", result.get(0).getState());
        assertNull(result.get(0).getImage());
    }

    @Test void newReviewSavesAuthoritativeSkuAndMerchantBeforeCompletion() {
        setup();
        when(social.orderReviews(1L)).thenReturn(List.of(receipt(first)));
        CommentCreateDTO input = new CommentCreateDTO();
        input.setOrderId(1L); input.setOrderDetailId(102L); input.setItemId(21L);
        input.setSkuId(32L); input.setRating(5); input.setContent("尺码合适");
        reviews.submit(input);
        var capture = org.mockito.ArgumentCaptor.forClass(VerifiedReviewDTO.class);
        var ordered = inOrder(social, jdbc);
        ordered.verify(social).saveVerifiedReview(capture.capture());
        ordered.verify(jdbc).update(contains("SET status=6"), eq(1L));
        assertEquals(7L, capture.getValue().getMerchantId());
        assertEquals(32L, capture.getValue().getSkuId());
        assertEquals("衬衣 / 黑 L", capture.getValue().getItemName());
    }

    private void setup() {
        UserContext.setUser(10L);
        when(jdbc.queryForList(contains("FROM `order`"), eq(Long.class), eq(1L), eq(10L))).thenReturn(List.of(1L));
        when(mapper.selectById(1L)).thenReturn(parent);
        @SuppressWarnings("unchecked") LambdaQueryChainWrapper<OrderDetail> query = mock(LambdaQueryChainWrapper.class, RETURNS_SELF);
        when(details.lambdaQuery()).thenReturn(query);
        when(query.list()).thenReturn(List.of(first, second));
        when(jdbc.queryForList(contains("FROM order_store_package"), eq(1L)))
                .thenReturn(List.of(Map.of("merchant_id", 7L, "status", 4, "paid_amount", 100L, "refunded_amount", 0L)));
    }

    private static ReviewReceiptDTO receipt(OrderDetail detail) {
        ReviewReceiptDTO dto = new ReviewReceiptDTO();
        dto.setOrderDetailId(detail.getId()); dto.setItemId(detail.getItemId());
        return dto;
    }
}
