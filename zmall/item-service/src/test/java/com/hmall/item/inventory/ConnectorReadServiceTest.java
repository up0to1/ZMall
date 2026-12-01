package com.hmall.item.inventory;

import com.hmall.common.connector.ConnectorAccessContext;
import com.hmall.common.connector.GlobalCommitVerifier;
import org.junit.jupiter.api.Test;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class ConnectorReadServiceTest {
    @Test void rejectsWrongScopeBeforeAttemptingSourceReads() {
        var service = new ConnectorReadService(null, xid -> GlobalCommitVerifier.CommitState.UNKNOWN);
        var catalogOnly = new ConnectorAccessContext("k1", 71, "store-a", Set.of("catalog:read"));
        assertThrows(SecurityException.class, () -> service.inventory(catalogOnly, null, 10));
        assertThrows(SecurityException.class, () -> service.receipts(catalogOnly, null, 10));
    }

    @Test void rejectsOutOfRangePageSizeBeforeOpeningSourceData() {
        var service = new ConnectorReadService(null, xid -> GlobalCommitVerifier.CommitState.UNKNOWN);
        var access = new ConnectorAccessContext("k1", 71, "store-a", Set.of("catalog:read"));
        assertThrows(IllegalArgumentException.class, () -> service.catalog(access, null, 101));
    }

    @Test void catalogProjectionContainsOnlySkuCatalogFactsGroupedByParent() {
        List<Map<String, Object>> products = new ArrayList<>();
        products.add(new HashMap<>(Map.of("external_product_id", "10")));
        products.add(new HashMap<>(Map.of("external_product_id", "20")));
        List<Map<String, Object>> rows = List.of(
                Map.ofEntries(Map.entry("id", 101L), Map.entry("spu_id", 10L), Map.entry("sku_code", "A-RED"),
                        Map.entry("name", "Red"), Map.entry("price", 1299), Map.entry("revision", 4L),
                        Map.entry("image", "red.png"), Map.entry("spec_json", "{\"color\":\"red\"}"),
                        Map.entry("bar_code", "111"), Map.entry("status", 1),
                        Map.entry("update_time", "2026-10-20T10:00:00")),
                Map.ofEntries(Map.entry("id", 102L), Map.entry("spu_id", 10L), Map.entry("sku_code", "A-BLUE"),
                        Map.entry("name", "Blue"), Map.entry("price", 1399), Map.entry("revision", 5L),
                        Map.entry("image", "blue.png"), Map.entry("spec_json", "{\"color\":\"blue\"}"),
                        Map.entry("bar_code", "222"), Map.entry("status", 1),
                        Map.entry("update_time", "2026-10-20T10:01:00")));

        ConnectorReadService.attachSkuRows(products, rows);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> productSkus = (List<Map<String, Object>>) products.get(0).get("skus");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> emptyProductSkus = (List<Map<String, Object>>) products.get(1).get("skus");
        assertEquals(2, productSkus.size());
        assertEquals("101", productSkus.get(0).get("external_sku_id"));
        assertEquals("10", productSkus.get(0).get("external_product_id"));
        assertEquals(4L, productSkus.get(0).get("revision"));
        assertFalse(productSkus.get(0).containsKey("stock_qty"));
        assertTrue(emptyProductSkus.isEmpty());
    }

    @Test void receiptLineProjectionIncludesStableLineIdentity() {
        Map<String, Object> row = new HashMap<>();
        row.put("line_id", "line-9"); row.put("item_id", 10L); row.put("sku_id", 101L);
        row.put("quantity", 3); row.put("inventory_revision", 6L);

        Map<String, Object> result = ConnectorReadService.connectorReceiptLine(row);

        assertEquals("line-9", result.get("line_id"));
        assertEquals("10", result.get("external_product_id"));
        assertEquals("101", result.get("external_sku_id"));
        assertEquals(3, result.get("quantity"));
        assertEquals(6L, result.get("inventory_revision"));
    }

    @Test void receiptTimestampIsSerializedAsAnExplicitInstant() {
        assertTrue(ConnectorReadService.instantText(Timestamp.valueOf("2026-10-22 08:00:00")).endsWith("Z"));
    }
}
