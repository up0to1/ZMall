package com.hmall.item.inventory;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.common.exception.BadRequestException;
import com.hmall.item.domain.po.Item;
import io.seata.core.context.RootContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Catalog invalidation facts, not inventory movements; relay still requires global commit proof. */
@Service
public class CatalogRevisionWriter {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json = new ObjectMapper();

    public CatalogRevisionWriter(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public void record(Item current) {record(current,false);}

    /** Legacy/flash-sale products lack the normal cache and catalog revision baseline. */
    public void recordProjectionChange(long itemId) { new ItemSyncEventWriter(jdbc).record(itemId); }

    public void record(Item current,boolean creation) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("商品版本与事件必须和资料修改在同一事务中");
        }
        if (current.getCreater() == null || current.getCreater() <= 0) {
            throw new BadRequestException("商品缺少可信商家归属，需要先对账");
        }
        long before = Objects.requireNonNull(jdbc.queryForObject(
                "SELECT catalog_revision FROM item WHERE id=? FOR UPDATE", Long.class, current.getId()));
        long revision = Math.addExact(before, 1L);
        if (jdbc.update("UPDATE item SET catalog_revision=? WHERE id=? AND catalog_revision=?",
                revision, current.getId(), before) != 1) {
            throw new InventoryConflictException("商品版本发生并发变化");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("external_product_id", current.getId().toString());
        payload.put("revision", revision); payload.put("status", current.getStatus());
        payload.put("deleted", Integer.valueOf(3).equals(current.getStatus()));
        payload.put("observed_at", Instant.now().toString());
        // The consumer re-reads the authorized resource; never embed a partial/EAV-stale snapshot here.
        try {
            jdbc.update("INSERT INTO connector_outbox (event_id,event_type,merchant_id,resource_id,resource_revision,global_xid,payload) "
                            + "VALUES (?,'catalog.product.changed',?,?,?,?,?)", UUID.randomUUID().toString(),
                    current.getCreater(), current.getId().toString(), revision, RootContext.getXID(), json.writeValueAsString(payload));
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("商品事件序列化失败", error);
        }
        new com.hmall.item.cache.ItemCacheVersionWriter(jdbc).record(current.getId(),creation);
    }
}
