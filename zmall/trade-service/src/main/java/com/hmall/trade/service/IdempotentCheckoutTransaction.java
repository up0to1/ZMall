package com.hmall.trade.service;

import com.hmall.common.utils.UserContext;
import com.hmall.trade.domain.dto.OrderFormDTO;
import io.seata.spring.annotation.GlobalTransactional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Separate bean ensures both global and local transaction advice apply before reservation. */
@Service
public class IdempotentCheckoutTransaction {
    private final CheckoutRequestStore requests;
    private final IOrderService orders;
    private final CheckoutAttemptFence fence;
    public IdempotentCheckoutTransaction(CheckoutRequestStore requests,IOrderService orders,CheckoutAttemptFence fence){this.requests=requests;this.orders=orders;this.fence=fence;}
    @GlobalTransactional
    @Transactional(rollbackFor=Exception.class)
    public Long create(long user,String key,String hash,OrderFormDTO form) {
        if(!Long.valueOf(user).equals(UserContext.getUser()))throw CheckoutException.unconfirmed();
        fence.reserve(user,key,hash);
        CheckoutRequestStore.Request existing=requests.claim(user,key,hash);
        if(existing!=null)return requests.replay(existing,hash);
        Long order=orders.createOrder(form);
        if(order==null || order<=0)throw CheckoutException.unconfirmed();
        requests.complete(user,key,order);return order;
    }
}
