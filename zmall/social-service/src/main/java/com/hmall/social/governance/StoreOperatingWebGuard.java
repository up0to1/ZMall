package com.hmall.social.governance;

import com.hmall.common.exception.ForbiddenException;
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
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    @Around("execution(public * com.hmall.social.controller..*(..))")
    public Object guard(ProceedingJoinPoint invocation) throws Throwable {
        var attributes = RequestContextHolder.getRequestAttributes();
        if (!(attributes instanceof ServletRequestAttributes)) return invocation.proceed();
        var request = ((ServletRequestAttributes) attributes).getRequest();
        String path = request.getRequestURI();
        boolean read = "GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod())
                || "OPTIONS".equals(request.getMethod());
        boolean managed = path.equals("/shop/feed") || path.startsWith("/shop/feed/")
                || path.equals("/merchant/profile") || path.startsWith("/merchant/profile/")
                || path.startsWith("/merchant/addresses");
        if (read || !managed) return invocation.proceed();
        return transactions.execute(status -> {
            Long owner = UserContext.getUser();
            var states = jdbc.queryForList("SELECT state FROM shop_governance WHERE merchant_id=? FOR SHARE",
                    String.class, owner);
            if (owner == null || states.size() != 1 || !"ACTIVE".equals(states.get(0))) {
                throw new ForbiddenException("店铺当前不可开展新增经营");
            }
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
