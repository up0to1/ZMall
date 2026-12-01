package com.hmall.trade.service;

import com.hmall.api.client.ItemClient;
import com.hmall.api.dto.ItemDTO;
import com.hmall.common.config.RedisConstants;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.utils.UserContext;
import com.hmall.trade.domain.po.Coupon;
import com.hmall.trade.domain.po.SeckillCoupon;
import com.hmall.trade.domain.po.SeckillItem;
import com.hmall.trade.mapper.CouponMapper;
import com.hmall.trade.mapper.SeckillCouponMapper;
import com.hmall.trade.mapper.SeckillItemMapper;
import com.hmall.trade.service.impl.SeckillServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SeckillPreheatTest {
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final SeckillItemMapper items = mock(SeckillItemMapper.class);
    private final SeckillCouponMapper offers = mock(SeckillCouponMapper.class);
    private final CouponMapper coupons = mock(CouponMapper.class);
    private final ItemClient itemClient = mock(ItemClient.class);
    private final SeckillServiceImpl service = new SeckillServiceImpl(redis, null, null, items, offers, coupons, itemClient);

    @BeforeEach
    void signInMerchant() {
        UserContext.setUser(10L);
        when(redis.opsForValue()).thenReturn(values);
    }

    @AfterEach
    void clearUser() {
        UserContext.removeUser();
    }

    @Test
    void batchPreheatCountsOnlyOwnedUnexpiredItemsOnce() {
        var own = item(1L, 10L, LocalDateTime.now().plusHours(1));
        var foreign = item(2L, 20L, LocalDateTime.now().plusHours(1));
        var expired = item(3L, 10L, LocalDateTime.now().minusHours(1));
        when(items.selectBatchIds(List.of(1L, 2L, 3L, 1L))).thenReturn(List.of(own, foreign, expired));

        assertEquals(1, service.batchPreheatStock(List.of(1L, 2L, 3L, 1L)));
        verify(values).set(eq(RedisConstants.SECKILL_STOCK_KEY + 1), eq("4"), anyLong(), eq(TimeUnit.SECONDS));
        verify(values, never()).set(eq(RedisConstants.SECKILL_STOCK_KEY + 2), eq("4"), anyLong(), eq(TimeUnit.SECONDS));
        assertThrows(BadRequestException.class, () -> service.preheatStockToRedis(3L));
    }

    @Test
    void batchPreheatCountsOnlyOwnedUnexpiredCouponsOnce() {
        var own = coupon(1L, 10L, LocalDateTime.now().plusHours(1));
        var foreign = coupon(2L, 20L, LocalDateTime.now().plusHours(1));
        var expired = coupon(3L, 10L, LocalDateTime.now().minusHours(1));
        when(offers.selectBatchIds(List.of(1L, 2L, 3L, 1L))).thenReturn(List.of(own, foreign, expired));

        assertEquals(1, service.batchPreheatCouponStock(List.of(1L, 2L, 3L, 1L)));
        verify(values).set(eq(RedisConstants.SECKILL_COUPON_STOCK_KEY + 1), eq("4"), anyLong(), eq(TimeUnit.SECONDS));
        verify(values, never()).set(eq(RedisConstants.SECKILL_COUPON_STOCK_KEY + 2), eq("4"), anyLong(), eq(TimeUnit.SECONDS));
        assertThrows(BadRequestException.class, () -> service.preheatCouponStockToRedis(3L));
    }

    @Test
    void emptySelectionDoesNotReadAllMerchantsActivities() {
        assertEquals(0, service.batchPreheatStock(null));
        assertEquals(0, service.batchPreheatCouponStock(List.of()));
        verifyNoInteractions(items, offers);
    }

    private SeckillItem item(long id, long owner, LocalDateTime end) {
        SeckillItem item = new SeckillItem();
        item.setItemId(id);
        item.setSeckillStock(4);
        item.setRushEndTime(end);
        ItemDTO catalogItem = new ItemDTO();
        catalogItem.setCreater(owner);
        when(items.selectById(id)).thenReturn(item);
        when(itemClient.queryItemById(id)).thenReturn(catalogItem);
        return item;
    }

    private SeckillCoupon coupon(long id, long owner, LocalDateTime end) {
        SeckillCoupon offer = new SeckillCoupon();
        offer.setCouponId(id);
        offer.setSeckillStock(4);
        offer.setRushEndTime(end);
        Coupon coupon = new Coupon();
        coupon.setCreater(owner);
        when(offers.selectById(id)).thenReturn(offer);
        when(coupons.selectById(id)).thenReturn(coupon);
        return offer;
    }
}
