package com.hmall.user.recommendation;

import com.hmall.api.client.ItemClient;
import com.hmall.api.dto.ItemDTO;
import com.hmall.common.utils.UserContext;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.LinkedHashMap;
import java.util.Map;

@Aspect
@Component
public class BrowseRecommendationAspect {
    private final RecommendationEventProducer producer;
    private final ItemClient items;
    private final TransactionTemplate transactions;

    public BrowseRecommendationAspect(RecommendationEventProducer producer, ItemClient items,
                                      PlatformTransactionManager manager) {
        this.producer = producer;
        this.items = items;
        this.transactions = new TransactionTemplate(manager);
    }

    @Around("execution(* com.hmall.user.service.impl.UserBrowseHistoryServiceImpl.recordView(..))")
    public Object record(ProceedingJoinPoint invocation) throws Throwable {
        Long user = UserContext.getUser();
        Long itemId = (Long) invocation.getArgs()[0];
        if (user == null || user <= 0 || itemId == null || itemId <= 0) return invocation.proceed();
        ItemDTO item = items.queryItemById(itemId);
        if (item == null || !itemId.equals(item.getId()) || item.getCreater() == null || item.getCreater() <= 0) {
            return invocation.proceed();
        }
        Map<String,String> attributes = new LinkedHashMap<>();
        attributes.put("category", item.getCategory());
        attributes.put("brand", item.getBrand());
        try {
            return transactions.execute(status -> {
                Long store = producer.resolveStore(item.getCreater());
                Long revision = store == null ? null : producer.lockConsent(user, store);
                try {
                    Object result = invocation.proceed();
                    if (revision != null) producer.enqueue(user, store, itemId, revision, item.getCreater(), attributes);
                    return result;
                } catch (Throwable failure) {
                    throw new InvocationFailure(failure);
                }
            });
        } catch (InvocationFailure failure) {
            throw failure.getCause();
        }
    }

    private static final class InvocationFailure extends RuntimeException {
        private InvocationFailure(Throwable cause) { super(cause); }
    }
}
