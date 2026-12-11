package com.hmall.item.inventory;

import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import com.hmall.common.constants.MqConstants;
import com.hmall.common.utils.RabbitMqHelper;
import com.hmall.item.cache.ItemCacheCommitVerifier;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ItemSyncRelayTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final RabbitMqHelper mq = mock(RabbitMqHelper.class);
    private final com.hmall.common.connector.GlobalCommitVerifier proof = mock(com.hmall.common.connector.GlobalCommitVerifier.class);
    private final ItemCacheCommitVerifier verifier = new ItemCacheCommitVerifier(() -> null, proof::status);
    private final ItemSyncRelay relay = new ItemSyncRelay(jdbc, verifier, mq);

    private void event(String xid, boolean proven) {
        Map<String,Object> row = new HashMap<>();
        row.put("event_seq", 10L); row.put("event_id", "event-10"); row.put("item_id", 7L);
        row.put("attempts", 0); row.put("proven", proven); row.put("global_xid", xid);
        when(jdbc.queryForList(anyString())).thenReturn(List.of(row));
    }

    @Test void globalUnknownNeverPublishes() {
        event("pending", false);
        when(proof.status("pending")).thenReturn(CommitState.UNKNOWN);
        assertEquals(0, relay.runBatch());
        verifyNoInteractions(mq);
        verify(jdbc).update(contains("next_attempt_at"), eq(10L), eq(1), eq("GLOBAL_UNCONFIRMED"), eq(1), eq("GLOBAL_UNCONFIRMED"));
    }

    @Test void brokerFailureDoesNotMarkDeliveredAndRetriesWithStableIdentity() {
        event("committed", false);
        when(proof.status("committed")).thenReturn(CommitState.COMMITTED);
        var payload = Map.of("itemId", 7L, "eventId", "event-10", "revision", 10L);
        doThrow(new IllegalStateException("unroutable")).doNothing().when(mq)
                .sendConfirmed(MqConstants.ITEM_SYNC_EXCHANGE, MqConstants.ITEM_SYNC_UPSERT_KEY, payload);
        assertEquals(0, relay.runBatch());
        verify(jdbc, never()).update(contains("SET status='DELIVERED'"), anyLong());
        event("committed", true);
        assertEquals(1, relay.runBatch());
        verify(mq, times(2)).sendConfirmed(MqConstants.ITEM_SYNC_EXCHANGE, MqConstants.ITEM_SYNC_UPSERT_KEY, payload);
        verify(jdbc).update(contains("SET status='DELIVERED'"), eq(10L));
        verify(proof, times(1)).status("committed");
    }
}
