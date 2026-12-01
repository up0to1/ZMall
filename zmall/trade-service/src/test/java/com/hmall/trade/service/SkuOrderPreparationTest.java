package com.hmall.trade.service;

import com.hmall.api.client.SkuClient;
import com.hmall.api.dto.*;
import com.hmall.common.exception.BadRequestException;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SkuOrderPreparationTest {
    @Test void versionlessQuoteCannotProceedToCheckout() {
        var sku=new SkuDTO();sku.setId(101L);sku.setSpuId(1L);sku.setStatus(1);sku.setStock(5);sku.setPrice(1000);
        var source=mock(SkuClient.class);when(source.querySkuByIds(anyCollection())).thenReturn(List.of(sku));
        assertThrows(BadRequestException.class,()->assembler.prepare(
                List.of(new OrderDetailDTO().setItemId(1L).setSkuId(101L).setNum(1)),List.of(item()),source));
    }
    private final SkuOrderAssembler assembler = new SkuOrderAssembler();
    private ItemDTO item() {
        var i = new ItemDTO(); i.setId(1L); i.setPrice(9999); i.setCostPrice(500); i.setCreater(7L);
        i.setName("shirt"); i.setImage("product.png"); i.setStatus(1); i.setItemType(1); return i;
    }
    private SkuDTO sku(long id, int price, int defaultSku) {
        var s = new SkuDTO(); s.setId(id); s.setSpuId(1L); s.setStatus(1); s.setStock(5);
        s.setPrice(price); s.setName("size-" + id); s.setIsDefault(defaultSku); s.setRevision(0L); return s;
    }
    @Test void quoteUsesVariantPricesAndProductCostMerchantSnapshots() {
        var source = mock(SkuClient.class);
        when(source.querySkuByIds(anyCollection())).thenReturn(Arrays.asList(sku(101, 1000, 1), sku(102, 1500, 0)));
        var rows = assembler.prepare(Arrays.asList(new OrderDetailDTO().setItemId(1L).setSkuId(101L).setNum(1),
                new OrderDetailDTO().setItemId(1L).setSkuId(102L).setNum(2)), List.of(item()), source);
        assertEquals(4000, assembler.total(rows)); assertEquals(2, rows.size());
        assertEquals(500, rows.get(1).getCostPrice()); assertEquals(7L, rows.get(0).getMerchantId());
        assertEquals("product.png", rows.get(0).getImage());
    }
    @Test void missingVariantOnlyForNewInputResolvesUniqueActiveDefaultWithoutMutatingCaller() {
        var source = mock(SkuClient.class);
        when(source.querySkusBySpuId(1L)).thenReturn(List.of(sku(101, 1000, 1), sku(102, 1500, 0)));
        when(source.querySkuByIds(anyCollection())).thenReturn(List.of(sku(101, 1000, 1)));
        var input = new OrderDetailDTO().setItemId(1L).setNum(2);
        var rows = assembler.prepare(List.of(input), List.of(item()), source);
        assertEquals(101L, rows.get(0).getSkuId()); assertEquals(2000, assembler.total(rows));
        assertNull(input.getSkuId());
    }
    @Test void ambiguousDefaultAndInactiveProductFailBeforePersistence() {
        var source = mock(SkuClient.class);
        when(source.querySkusBySpuId(1L)).thenReturn(List.of(sku(101, 1000, 1), sku(102, 1500, 1)));
        assertThrows(BadRequestException.class, () -> assembler.prepare(List.of(new OrderDetailDTO().setItemId(1L).setNum(1)), List.of(item()), source));
        var inactive = item(); inactive.setStatus(2);
        assertThrows(BadRequestException.class, () -> assembler.prepare(List.of(new OrderDetailDTO().setItemId(1L).setSkuId(101L).setNum(1)), List.of(inactive), source));
    }
    @Test void unavailableSkuResponseAndSeckillAreNotSilentlyPricedAsSpu() {
        var source = mock(SkuClient.class);
        when(source.querySkuByIds(anyCollection())).thenReturn(Collections.emptyList());
        var line = new OrderDetailDTO().setItemId(1L).setSkuId(101L).setNum(1);
        assertThrows(BadRequestException.class, () -> assembler.prepare(List.of(line), List.of(item()), source));
        var special = item(); special.setItemType(2);
        assertThrows(BadRequestException.class, () -> assembler.prepare(List.of(line), List.of(special), source));
    }
}
