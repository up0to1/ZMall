package com.hmall.cart.service.impl;

import com.hmall.api.client.ItemClient;
import com.hmall.api.client.SkuClient;
import com.hmall.api.client.UserClient;
import com.hmall.api.dto.ItemDTO;
import com.hmall.api.dto.SkuDTO;
import com.hmall.cart.config.CartProPerties;
import com.hmall.cart.domain.dto.CartFormDTO;
import com.hmall.cart.domain.po.Cart;
import com.hmall.cart.mapper.CartMapper;
import com.hmall.common.exception.BizIllegalException;
import com.hmall.common.utils.RabbitMqHelper;
import com.hmall.common.utils.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CartServiceSkuEligibilityTest {
    private final ItemClient itemClient = mock(ItemClient.class);
    private final SkuClient skuClient = mock(SkuClient.class);
    private final UserClient userClient = mock(UserClient.class);
    private final CartProPerties properties = new CartProPerties();
    private final RabbitMqHelper rabbitMqHelper = mock(RabbitMqHelper.class);
    private final CartMapper cartMapper = mock(CartMapper.class);
    private final CartServiceImpl service = new CartServiceImpl(
            itemClient, skuClient, userClient, properties, rabbitMqHelper);

    @BeforeEach
    void setUp() {
        UserContext.setUser(42L);
        properties.setMaxItems(100);
        ReflectionTestUtils.setField(service, "baseMapper", cartMapper);
        when(cartMapper.selectCount(any())).thenReturn(0);
        when(itemClient.queryItemById(10L)).thenReturn(activeItem(10L));
    }

    @AfterEach
    void tearDown() {
        UserContext.removeUser();
    }

    @Test
    void checkoutWithoutAnOrderTransactionCannotTouchCartRows() {
        var line = new com.hmall.api.dto.OrderDetailDTO().setItemId(10L).setSkuId(11L)
                .setCartRowId(7L).setCartOriginalNum(1).setNum(1);
        assertThrows(BizIllegalException.class, () -> service.checkoutRows(42L, java.util.List.of(line)));
        verify(cartMapper, never()).selectById(any());
    }

    @Test
    void checkoutRejectsAnotherShoppersCartEvenInsideAnOrderTransaction() {
        var line = new com.hmall.api.dto.OrderDetailDTO().setItemId(10L).setSkuId(11L)
                .setCartRowId(7L).setCartOriginalNum(1).setNum(1);
        io.seata.core.context.RootContext.bind("fixture:8091:123");
        try {
            when(cartMapper.selectById(7L)).thenReturn(new Cart().setId(7L).setUserId(99L).setItemId(10L));
            assertThrows(BizIllegalException.class, () -> service.checkoutRows(42L, java.util.List.of(line)));
            verify(cartMapper, never()).delete(any());
        } finally {
            io.seata.core.context.RootContext.unbind();
        }
    }

    @Test
    void rejectsActiveProductWithoutDefaultSkuInsteadOfAddingLegacyItemOnlyCartLine() {
        when(skuClient.queryDefaultSkuBySpuId(10L)).thenReturn(null);

        assertThrows(BizIllegalException.class, () -> service.addItem2Cart(form(10L, null)));

        verify(cartMapper, never()).insert(any(Cart.class));
    }

    @Test
    void rejectsSkuThatBelongsToAnotherProduct() {
        when(skuClient.querySkuById(21L)).thenReturn(sku(21L, 20L, 1));

        assertThrows(BizIllegalException.class, () -> service.addItem2Cart(form(10L, 21L)));

        verify(cartMapper, never()).insert(any(Cart.class));
    }

    @Test
    void rejectsDisabledSku() {
        when(skuClient.querySkuById(11L)).thenReturn(sku(11L, 10L, 0));

        assertThrows(BizIllegalException.class, () -> service.addItem2Cart(form(10L, 11L)));

        verify(cartMapper, never()).insert(any(Cart.class));
    }

    @Test
    void rejectsProductThatIsNotOnSale() {
        ItemDTO item = activeItem(10L);
        item.setStatus(2);
        when(itemClient.queryItemById(10L)).thenReturn(item);
        when(skuClient.querySkuById(11L)).thenReturn(sku(11L, 10L, 1));

        assertThrows(BizIllegalException.class, () -> service.addItem2Cart(form(10L, 11L)));

        verify(cartMapper, never()).insert(any(Cart.class));
    }

    @Test
    void addsCartLineForAnActiveProductAndItsActiveSku() {
        when(skuClient.querySkuById(11L)).thenReturn(sku(11L, 10L, 1));
        when(cartMapper.insert(any(Cart.class))).thenReturn(1);

        service.addItem2Cart(form(10L, 11L));

        verify(cartMapper).insert(any(Cart.class));
    }

    private static CartFormDTO form(Long itemId, Long skuId) {
        CartFormDTO form = new CartFormDTO();
        form.setItemId(itemId);
        form.setSkuId(skuId);
        return form;
    }

    private static ItemDTO activeItem(Long id) {
        ItemDTO item = new ItemDTO();
        item.setId(id);
        item.setStatus(1);
        item.setItemType(1);
        item.setName("catalog item");
        item.setPrice(1000);
        return item;
    }

    private static SkuDTO sku(Long id, Long itemId, Integer status) {
        SkuDTO sku = new SkuDTO();
        sku.setId(id);
        sku.setSpuId(itemId);
        sku.setStatus(status);
        sku.setPrice(1000);
        sku.setStock(5);
        return sku;
    }
}
