package com.hmall.item.inventory;

import io.seata.core.context.RootContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;

/** Durable invalidation; the consumer reads the current complete product, not an old snapshot. */
public final class ItemSyncEventWriter {
    private final JdbcTemplate jdbc;

    public ItemSyncEventWriter(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public void record(long itemId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("商品同步事件必须与商品变更处于同一事务");
        }
        jdbc.update("INSERT INTO item_sync_event(event_id,item_id,global_xid) VALUES(?,?,?)",
                UUID.randomUUID().toString(), itemId, RootContext.getXID());
    }
}
