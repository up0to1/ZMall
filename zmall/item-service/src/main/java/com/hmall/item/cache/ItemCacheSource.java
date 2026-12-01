package com.hmall.item.cache;

import com.hmall.common.connector.GlobalCommitVerifier;
import com.hmall.common.utils.BeanUtils;
import com.hmall.api.dto.ItemDTO;
import com.hmall.item.service.IItemService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.*;
import io.seata.core.context.RootContext;
import java.util.function.Supplier;

/** Master-database boundary for version probes and complete detail snapshots. */
public final class ItemCacheSource implements VersionedItemCache.Source {
    private final JdbcTemplate jdbc;private final IItemService items;private final GlobalCommitVerifier verifier;
    private final TransactionTemplate reads;
    public ItemCacheSource(JdbcTemplate jdbc,PlatformTransactionManager manager,IItemService items,GlobalCommitVerifier verifier) {
        this.jdbc=jdbc;this.items=items;this.verifier=verifier;
        reads=new TransactionTemplate(manager);reads.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);reads.setReadOnly(true);reads.setTimeout(5);
    }
    public VersionedItemCache.Head head(long id) {return isolated(()->readHead(id));}
    private VersionedItemCache.Head readHead(long id) {
        var rows=jdbc.queryForList("SELECT CAST(i.item_type AS SIGNED) AS item_type,s.version_token FROM item i "
                + "LEFT JOIN item_detail_cache_state s ON s.item_id=i.id WHERE i.id=?",id);
        if(rows.isEmpty())return new VersionedItemCache.Head(null,false,true);
        var row=rows.get(0);String token=(String)row.get("version_token");Object type=row.get("item_type");
        boolean confirmed=token!=null && !token.isBlank() && type instanceof Number && ((Number)type).intValue()==1;
        var xids=jdbc.query("SELECT e.global_xid FROM item_detail_cache_event e LEFT JOIN item_detail_cache_delivery d ON d.event_id=e.event_id "
                + "WHERE e.item_id=? AND e.global_xid IS NOT NULL AND (d.commit_proven IS NULL OR d.commit_proven=FALSE) "
                + "ORDER BY e.created_at,e.event_id LIMIT 101",(rs,n)->rs.getString(1),id);
        if(xids.size()>100)confirmed=false;
        for(String xid:xids)if(verifier.status(xid)!=GlobalCommitVerifier.CommitState.COMMITTED){confirmed=false;break;}
        return new VersionedItemCache.Head(token,true,confirmed);
    }
    public VersionedItemCache.Snapshot load(long id) {
        return isolated(()->{
            var head=readHead(id);
            if(!head.exists||!head.confirmed)return new VersionedItemCache.Snapshot(head,null);
            var item=items.getById(id);if(item==null)throw new ItemStateUnconfirmedException();
            if(Integer.valueOf(3).equals(item.getStatus()))return new VersionedItemCache.Snapshot(head,null);
            var dto=BeanUtils.copyBean(item,ItemDTO.class);items.fillEavAttrs(dto);
            return new VersionedItemCache.Snapshot(head,dto);
        });
    }
    private <T>T isolated(Supplier<T> query) {
        if(RootContext.getXID()!=null||TransactionSynchronizationManager.isActualTransactionActive())throw new ItemStateUnconfirmedException();
        try{return reads.execute(s->query.get());}
        catch(org.springframework.dao.DataAccessException|org.springframework.transaction.TransactionException unavailable){throw new ItemStateUnconfirmedException();}
    }
}
