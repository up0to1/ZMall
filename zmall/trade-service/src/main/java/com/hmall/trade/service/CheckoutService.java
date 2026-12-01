package com.hmall.trade.service;

import com.hmall.common.utils.UserContext;
import com.hmall.trade.domain.dto.OrderFormDTO;
import io.seata.core.context.RootContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** No transaction here: only a confirmed original decision can be presented as checkout success. */
@Service
@Slf4j
public class CheckoutService {
    private final CheckoutRequestStore requests;
    private final IdempotentCheckoutTransaction transaction;
    private final CheckoutAttemptFence fence;
    @Autowired(required = false)
    private SeataDecisionJournal journal;

    public CheckoutService(CheckoutRequestStore requests,IdempotentCheckoutTransaction transaction,CheckoutAttemptFence fence){this.requests=requests;this.transaction=transaction;this.fence=fence;}

    public Long submitLegacy(OrderFormDTO form, String key) {
        // A normal Seata session may disappear after commit. Require the durable decision
        // source before accepting a keyed legacy order, so a retry can prove its outcome.
        if (journal == null || !journal.isReadable()) throw CheckoutException.unconfirmed();
        return submit(form, key);
    }
    public Long submit(OrderFormDTO form,String key) {
        Long user=UserContext.getUser();
        if(user==null || user<=0)throw new CheckoutException(401,"CHECKOUT_AUTH_REQUIRED","需要登录后下单");
        requests.validateKey(key);String hash=requests.fingerprint(form);
        // HTTP checkout is a root operation, never a caller-supplied global branch.
        if(TransactionSynchronizationManager.isActualTransactionActive() || RootContext.getXID()!=null)throw CheckoutException.unconfirmed();
        try {
            CheckoutRequestStore.Request existing=requests.find(user,key);
            if(existing!=null)return requests.replay(existing,hash);
            fence.checkRetry(user,key,hash);
            transaction.create(user,key,hash,form);
            return requests.replay(requests.find(user,key),hash);
        } catch(CheckoutException safe){throw safe;}
        catch (RuntimeException error) {
            // Keep local diagnosis possible without logging checkout payloads or customer data.
            var causes = new java.util.StringJoiner(" -> ");
            Throwable cause = error;
            for (int depth = 0; cause != null && depth < 6; depth++, cause = cause.getCause()) {
                causes.add(cause.getClass().getSimpleName());
            }
            log.warn("Checkout transaction did not complete: {}", causes);
            throw CheckoutException.unconfirmed();
        }
    }
}
