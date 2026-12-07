package com.hmall.item.config;

import com.hmall.common.utils.UserContext;
import com.hmall.item.service.StoreOperatingGuard;
import com.hmall.item.controller.OutfitController;
import lombok.RequiredArgsConstructor;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Aspect
@Component
@RequiredArgsConstructor
public class StoreOperatingWebConfig {
    private final StoreOperatingGuard stores;
    private final TransactionTemplate transactions;

    @Around("execution(public * com.hmall.item.controller..*(..))")
    public Object guardMerchantMutation(ProceedingJoinPoint invocation) throws Throwable {
        var attributes = RequestContextHolder.getRequestAttributes();
        if (!(attributes instanceof ServletRequestAttributes)) return invocation.proceed();
        var request = ((ServletRequestAttributes) attributes).getRequest();
        String path = request.getRequestURI();
        boolean managedPath = path.equals("/items/admin") || path.startsWith("/items/admin/")
                || path.startsWith("/items/size-chart/shop");
        boolean read = "GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod())
                || "OPTIONS".equals(request.getMethod());
        if (!managedPath || read) return invocation.proceed();
        // Consumer outfit records retain their historical /admin path.
        // Ownership is enforced by the outfit record service.
        if (invocation.getTarget() instanceof OutfitController) return invocation.proceed();
        if ("POST".equals(request.getMethod()) && path.matches("/items/admin/legacy-returns/platform/(?:packages/)?[1-9][0-9]*/close"))
            return invocation.proceed();
        // Historical receipts take their own governance lock and allow frozen stores.
        if ("POST".equals(request.getMethod()) && path.matches("/items/admin/legacy-returns/[1-9][0-9]*/receipt"))
            return invocation.proceed();
        return transactions.execute(status -> {
            stores.requireActive(UserContext.getUser());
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
