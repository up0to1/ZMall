package com.hmall.trade.service;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.hmall.common.connector.GlobalCommitVerifier;
import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import io.seata.core.context.RootContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.List;
import java.util.Map;

/** Durable attempt identity, intentionally NOT part of the business AT rollback. */
@Service
public class CheckoutAttemptFence {
    private final JdbcTemplate jdbc;
    private final GlobalCommitVerifier verifier;
    private final TransactionTemplate independent;
    public CheckoutAttemptFence(JdbcTemplate jdbc,PlatformTransactionManager manager,GlobalCommitVerifier verifier) {
        this.jdbc=jdbc;this.verifier=verifier;independent=new TransactionTemplate(manager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        independent.setTimeout(10);
    }
    /** Fast gate before even starting another global transaction. Reserve repeats it under a row lock. */
    public void checkRetry(long user,String key,String hash) {
        List<Map<String,Object>> rows=jdbc.queryForList("SELECT payload_hash,attempt_xid FROM checkout_attempt_fence WHERE user_id=? AND request_key=?",user,key);
        if(!rows.isEmpty())canReplace(rows.get(0),user,key,hash);
    }
    public void reserve(long user,String key,String hash) {
        String xid=RootContext.getXID();
        if(xid==null || xid.isBlank() || xid.length()>128 || !TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("尝试记录需要已开启的下单全局和本地事务");
        // REQUIRES_NEW suspends the original bound connection; unbinding XID prevents a new AT branch.
        // Both contexts are restored before ANY business order/stock write.
        String original=RootContext.unbind();
        try {
            independent.execute(status->{
                jdbc.update("INSERT INTO checkout_attempt_fence(id,user_id,request_key,payload_hash,attempt_xid) VALUES(?,?,?,?,?) "
                        + "ON DUPLICATE KEY UPDATE payload_hash=payload_hash",IdWorker.getId(),user,key,hash,xid);
                Map<String,Object> row=jdbc.queryForMap("SELECT payload_hash,attempt_xid FROM checkout_attempt_fence WHERE user_id=? AND request_key=? FOR UPDATE",user,key);
                if(!xid.equals(row.get("attempt_xid"))) {
                    canReplace(row,user,key,hash);
                    jdbc.update("UPDATE checkout_attempt_fence SET attempt_xid=? WHERE user_id=? AND request_key=?",xid,user,key);
                } else if(!hash.equals(row.get("payload_hash")))throw conflict();
                return null;
            });
        } finally {RootContext.bind(original);}
    }
    private void canReplace(Map<String,Object> row,long user,String key,String hash) {
        if(!hash.equals(row.get("payload_hash")))throw conflict();
        String previous=(String)row.get("attempt_xid");
        // COMMITTED without its mapping is also unsafe; UNKNOWN/PENDING can never authorize a new order.
        if(previous==null || previous.isBlank() || verifier.status(previous)!=CommitState.ROLLED_BACK
                || jdbc.queryForObject("SELECT COUNT(*) FROM checkout_request WHERE user_id=? AND request_key=?",Integer.class,user,key)!=0)
            throw CheckoutException.unconfirmed();
    }
    private CheckoutException conflict(){return new CheckoutException(409,"CHECKOUT_KEY_CONFLICT","该请求键已用于不同订单内容，请先核对原订单");}
}
