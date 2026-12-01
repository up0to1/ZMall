package com.hmall.trade.service;

import com.hmall.api.client.ItemClient;
import com.hmall.api.dto.ItemDTO;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.utils.UserContext;
import lombok.RequiredArgsConstructor;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Aspect
@Component
@RequiredArgsConstructor
public class StoreOperatingWebGuard {
    private final TradeStoreOperatingGuard stores;
    private final ItemClient items;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    @Around("execution(public * com.hmall.trade.controller..*(..))")
    public Object guard(ProceedingJoinPoint invocation) throws Throwable {
        var attributes = RequestContextHolder.getRequestAttributes();
        if (!(attributes instanceof ServletRequestAttributes)) return invocation.proceed();
        var request = ((ServletRequestAttributes) attributes).getRequest();
        String path = request.getRequestURI();
        if ("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod())
                || "OPTIONS".equals(request.getMethod())) return invocation.proceed();
        boolean merchantWrite = path.equals("/coupons/admin") || path.startsWith("/coupons/admin/")
                || path.equals("/seckill/admin") || path.startsWith("/seckill/admin/");
        boolean couponPurchase = path.matches("/coupons/[0-9]+/(receive|purchase)");
        boolean couponSeckill = path.matches("/seckill/coupon/[0-9]+");
        boolean itemSeckill = path.matches("/seckill/[0-9]+");
        if (!merchantWrite && !couponPurchase && !couponSeckill && !itemSeckill) return invocation.proceed();
        return transactions.execute(status -> {
            Long merchantId = UserContext.getUser();
            if (couponPurchase || couponSeckill) {
                String id = path.split("/")[couponSeckill ? 3 : 2];
                var owners = jdbc.queryForList("SELECT creater FROM coupon WHERE id=?", Long.class, Long.valueOf(id));
                if (owners.size() != 1) throw new BadRequestException("优惠券不存在");
                merchantId = owners.get(0);
            } else if (itemSeckill) {
                ItemDTO item = items.queryItemById(Long.valueOf(path.substring("/seckill/".length())));
                if (item == null) throw new BadRequestException("商品不存在");
                merchantId = item.getCreater();
            }
            stores.requireActive(merchantId);
            try {
                return invocation.proceed();
            } catch (RuntimeException error) {
                throw error;
            } catch (Throwable error) {
                throw new IllegalStateException("经营操作失败", error);
            }
        });
    }
}
