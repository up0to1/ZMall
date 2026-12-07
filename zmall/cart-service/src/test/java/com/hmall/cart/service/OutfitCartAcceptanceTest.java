package com.hmall.cart.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.api.client.SkuClient;
import com.hmall.api.dto.SkuDTO;
import com.hmall.cart.domain.dto.CartFormDTO;
import com.hmall.common.exception.ForbiddenException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OutfitCartAcceptanceTest {
    final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    final ICartService carts = mock(ICartService.class);
    final SkuClient skus = mock(SkuClient.class);
    final OutfitCartAcceptanceService service = new OutfitCartAcceptanceService(jdbc,carts,skus,new ObjectMapper());
    void record(long owner) {
        when(jdbc.queryForList(anyString(),eq(9L))).thenReturn(List.of(Map.of(
                "user_id",owner,"accepted",1,"accepted_action","cart","outfit_json",
                "{\"items\":[{\"itemId\":1,\"skuId\":11},{\"itemId\":2,\"source\":\"wardrobe\"}]}")));
    }
    @Test void replayDoesNotIncrementEvenIfCartWasRemoved() {
        record(20);
        when(jdbc.update(anyString(),eq(20L),eq(9L))).thenReturn(0);
        service.accept(20L,9L);
        verifyNoInteractions(carts,skus);
    }
    @Test void rejectsAnotherUsersRecordBeforeReceiptOrCartWrites() {
        record(21);
        assertThrows(ForbiddenException.class,()->service.accept(20L,9L));
        verify(jdbc,never()).update(anyString(),eq(20L),eq(9L));
        verifyNoInteractions(carts);
    }
    @Test void writesSelectedSkuAndSkipsOwnedWardrobeItems() {
        record(20);
        when(jdbc.update(anyString(),eq(20L),eq(9L))).thenReturn(1);
        SkuDTO sku=new SkuDTO();sku.setId(11L);sku.setSpuId(1L);sku.setStatus(1);sku.setStock(5);
        when(skus.querySkuById(11L)).thenReturn(sku);
        service.accept(20L,9L);
        ArgumentCaptor<CartFormDTO> form=ArgumentCaptor.forClass(CartFormDTO.class);
        verify(carts).addItem2Cart(form.capture());
        assertEquals(11L,form.getValue().getSkuId());
        assertEquals("outfit-9",form.getValue().getBundleId());
    }
}
