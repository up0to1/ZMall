package com.hmall.trade.service;

import com.hmall.api.dto.OrderDetailDTO;
import com.hmall.api.dto.SkuDTO;
import com.hmall.common.exception.BadRequestException;
import org.junit.jupiter.api.Test;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class SkuOrderAssemblerTest {
    private final SkuOrderAssembler assembler = new SkuOrderAssembler();

    private OrderDetailDTO line(long sku, int quantity) {
        return new OrderDetailDTO().setItemId(1L).setSkuId(sku).setNum(quantity);
    }

    private Map<Long, SkuDTO> skus() {
        Map<Long, SkuDTO> result = new HashMap<>();
        for (long id : new long[]{101, 102}) {
            SkuDTO sku = new SkuDTO();
            sku.setId(id); sku.setSpuId(1L); sku.setName("spec-" + id);
            sku.setPrice(id == 101 ? 1000 : 1500); sku.setStock(10); sku.setStatus(1);
            result.put(id, sku);
        }
        return result;
    }

    @Test void variantsKeepTheirOwnPricesAndQuantities() {
        var rows = assembler.assemble(Arrays.asList(line(101, 1), line(102, 2)), skus());
        assertEquals(2, rows.size());
        assertEquals(4000, assembler.total(rows));
        assertEquals(1, rows.get(0).getNum());
        assertEquals(1500, rows.get(1).getPrice());
        assertEquals(4000, assembler.subtotalsByProduct(rows).get(1L));
    }

    @Test void duplicateSameVariantAggregatesWithoutLosingOtherVariant() {
        var rows = assembler.assemble(Arrays.asList(line(101, 1), line(101, 2), line(102, 1)), skus());
        assertEquals(2, rows.size());
        assertEquals(3, rows.get(0).getNum());
        assertEquals(4500, assembler.total(rows));
    }

    @Test void variantCannotBeAttachedToAnotherProduct() {
        var bad = line(101, 1).setItemId(2L);
        assertThrows(BadRequestException.class, () -> assembler.assemble(Collections.singletonList(bad), skus()));
    }

    @Test void missingVariantAndNonpositiveQuantityAreRejected() {
        assertThrows(BadRequestException.class, () -> assembler.assemble(Collections.singletonList(line(999, 1)), skus()));
        assertThrows(BadRequestException.class, () -> assembler.assemble(Collections.singletonList(line(101, 0)), skus()));
        assertThrows(BadRequestException.class, () -> assembler.assemble(Collections.emptyList(), skus()));
    }

    @Test void inactiveOrInsufficientVariantCannotBeQuoted() {
        var variants = skus(); variants.get(101L).setStatus(0);
        assertThrows(BadRequestException.class, () -> assembler.assemble(Collections.singletonList(line(101, 1)), variants));
        assertThrows(BadRequestException.class, () -> assembler.assemble(Collections.singletonList(line(102, 11)), skus()));
    }

    @Test void moneyOverflowDoesNotWrapToNegative() {
        var variants = skus(); variants.get(101L).setPrice(Integer.MAX_VALUE);
        assertThrows(BadRequestException.class,
                () -> assembler.total(assembler.assemble(Collections.singletonList(line(101, 2)), variants)));
    }
}
