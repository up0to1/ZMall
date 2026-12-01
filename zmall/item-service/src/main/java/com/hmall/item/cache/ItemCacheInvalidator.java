package com.hmall.item.cache;

import com.hmall.common.connector.GlobalCommitVerifier;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.*;
import org.springframework.transaction.TransactionDefinition;
import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import io.seata.core.context.RootContext;
import java.util.*;

public final class ItemCacheInvalidator {
    @FunctionalInterface public interface Evictor {void invalidate(long itemId,String beforeToken);}
    private final JdbcTemplate jdbc;private final TransactionTemplate consumerTx;
    private final GlobalCommitVerifier verifier;private final Evictor evictor;private final MeterRegistry metrics;
    public ItemCacheInvalidator(JdbcTemplate jdbc,PlatformTransactionManager manager,GlobalCommitVerifier verifier,Evictor evictor,MeterRegistry metrics) {
        this.jdbc=jdbc;this.verifier=verifier;this.evictor=evictor;this.metrics=metrics;
        consumerTx=new TransactionTemplate(manager);consumerTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
    private static final class Candidate {
        final String id,token,xid;final long item;final boolean proven;final int attempts;
        Candidate(String id,long item,String token,String xid,boolean proven,int attempts){
            this.id=id;this.item=item;this.token=token;this.xid=xid;this.proven=proven;this.attempts=attempts;
        }
    }
    public int runBatch(int limit){
        if(limit<1||limit>100)throw new IllegalArgumentException("Invalid invalidation batch size");
        if(RootContext.getXID()!=null||TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Invalidation must run outside producer transactions");
        var rows=jdbc.query("SELECT e.event_id,e.item_id,e.before_token,e.global_xid,COALESCE(d.commit_proven,FALSE),COALESCE(d.attempts,0) "
                + "FROM item_detail_cache_event e LEFT JOIN item_detail_cache_delivery d ON d.event_id=e.event_id "
                + "WHERE (d.event_id IS NULL OR (d.status='PENDING' AND d.next_attempt_at<=NOW(6))) "
                + "ORDER BY COALESCE(d.next_attempt_at,e.created_at),e.event_id LIMIT ?",
                (rs,n)->new Candidate(rs.getString(1),rs.getLong(2),rs.getString(3),rs.getString(4),rs.getBoolean(5),rs.getInt(6)),limit);
        int delivered=0;
        for(var row:rows) {
            try {
                CommitState decision=row.proven||row.xid==null?CommitState.COMMITTED:verifier.status(row.xid);
                if(decision!=CommitState.COMMITTED) {retry(row,decision==CommitState.ROLLED_BACK?"ROLLBACK_VISIBLE":"UNCONFIRMED");continue;}
                consumerTx.execute(s->{jdbc.update("INSERT INTO item_detail_cache_delivery(event_id,commit_proven) VALUES(?,TRUE) "
                        + "ON DUPLICATE KEY UPDATE commit_proven=TRUE",row.id);return null;});
                evictor.invalidate(row.item,row.token);
                consumerTx.execute(s->{jdbc.update("UPDATE item_detail_cache_delivery SET status='DELIVERED',last_error_code=NULL WHERE event_id=? AND commit_proven=TRUE",row.id);return null;});
                delivered++;event("delivered");
            }catch(RuntimeException unavailable){retry(row,"DELIVERY_FAILED");}
        }
        return delivered;
    }
    private void retry(Candidate row,String reason){
        int seconds=1<<Math.min(Math.max(row.attempts,0),8);
        consumerTx.execute(s->{jdbc.update("INSERT INTO item_detail_cache_delivery(event_id,attempts,next_attempt_at,last_error_code) "
                + "VALUES(?,1,DATE_ADD(NOW(6),INTERVAL ? SECOND),?) ON DUPLICATE KEY UPDATE "
                + "attempts=LEAST(attempts+1,2147483647),next_attempt_at=DATE_ADD(NOW(6),INTERVAL ? SECOND),last_error_code=?",
                row.id,seconds,reason,seconds,reason);return null;});
        event("retry");
    }
    private void event(String event){metrics.counter("mallwork.item.cache.invalidation.events","event",event).increment();}
}
