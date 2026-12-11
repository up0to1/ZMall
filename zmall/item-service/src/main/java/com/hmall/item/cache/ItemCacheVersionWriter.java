package com.hmall.item.cache;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import io.seata.core.context.RootContext;
import java.util.UUID;

/** Technical version changes are enlisted in the caller's existing business transaction. */
public final class ItemCacheVersionWriter {
    private final JdbcTemplate jdbc;
    public ItemCacheVersionWriter(JdbcTemplate jdbc){this.jdbc=jdbc;}
    public String record(long itemId,boolean allowCreate) {
        if(!TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("Cache version requires the business transaction");
        var parent=jdbc.queryForList("SELECT id FROM item WHERE id=? FOR UPDATE",itemId);
        if(parent.isEmpty())throw new IllegalArgumentException("Product does not exist");
        var states=jdbc.query("SELECT version_token FROM item_detail_cache_state WHERE item_id=? FOR UPDATE",(rs,n)->rs.getString(1),itemId);
        if(states.isEmpty()&&!allowCreate)throw new IllegalStateException("Product cache baseline is not prepared");
        String before=states.isEmpty()?null:states.get(0),after=UUID.randomUUID().toString();
        if(before==null)jdbc.update("INSERT INTO item_detail_cache_state(item_id,version_token) VALUES(?,?)",itemId,after);
        else if(jdbc.update("UPDATE item_detail_cache_state SET version_token=? WHERE item_id=? AND version_token=?",after,itemId,before)!=1)
            throw new IllegalStateException("Concurrent cache version change");
        jdbc.update("INSERT INTO item_detail_cache_event(event_id,item_id,before_token,after_token,global_xid) VALUES(?,?,?,?,?)",
                UUID.randomUUID().toString(),itemId,before,after,RootContext.getXID());
        // The same mutation (including SKU stock/price) invalidates the outfit projection.
        new com.hmall.item.inventory.ItemSyncEventWriter(jdbc).record(itemId);
        return after;
    }
}
