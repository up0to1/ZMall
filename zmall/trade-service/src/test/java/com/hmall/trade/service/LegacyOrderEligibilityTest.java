package com.hmall.trade.service;

import com.hmall.api.client.*;
import com.hmall.api.dto.*;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.utils.RabbitMqHelper;
import com.hmall.common.utils.UserContext;
import com.hmall.trade.domain.dto.OrderFormDTO;
import com.hmall.trade.domain.po.Order;
import com.hmall.trade.domain.po.OrderDetail;
import com.hmall.trade.mapper.*;
import com.hmall.trade.service.impl.OrderServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LegacyOrderEligibilityTest {
    private ItemClient itemClient;
    private SkuClient skuClient;

    @BeforeEach
    void setUp() {
        UserContext.setUser(20L);
        itemClient = mock(ItemClient.class);
        skuClient = mock(SkuClient.class);
    }

    @AfterEach
    void tearDown() {
        UserContext.removeUser();
    }

    @Test
    void compatibilityCheckoutRejectsInactiveProductBeforeSavingOrder() {
        when(itemClient.queryItemByIds(anyCollection())).thenReturn(List.of(item(2, 1)));
        CountingOrderService service = service();

        assertThrows(BadRequestException.class, () -> service.createOrder(form()));
        assertFalse(service.orderSaved);
    }

    @Test
    void compatibilityCheckoutRejectsSkuOwnedByAnotherProductBeforeSavingOrder() {
        when(itemClient.queryItemByIds(anyCollection())).thenReturn(List.of(item(1, 1)));
        SkuDTO foreignSku = sku(101L, 999L);
        when(skuClient.querySkuByIds(anyCollection())).thenReturn(List.of(foreignSku));
        CountingOrderService service = service();

        assertThrows(BadRequestException.class, () -> service.createOrder(form()));
        assertFalse(service.orderSaved);
    }

    @Test
    void compatibilityCheckoutRejectsUnknownProductTypeBeforeSavingOrder() {
        when(itemClient.queryItemByIds(anyCollection())).thenReturn(List.of(item(1, 3)));
        when(skuClient.querySkuByIds(anyCollection())).thenReturn(List.of(sku(101L, 1L)));
        CountingOrderService service = service();

        assertThrows(BadRequestException.class, () -> service.createOrder(form()));
        assertFalse(service.orderSaved);
    }

    @Test
    void compatibilityCheckoutUsesBothVariantPricesButDeductsTheProductStockOnce() {
        when(itemClient.queryItemByIds(anyCollection())).thenReturn(List.of(item(1, 1)));
        SkuDTO second = sku(102L, 1L);
        second.setPrice(1700);
        when(skuClient.querySkuByIds(anyCollection())).thenReturn(List.of(sku(101L, 1L), second));
        OrderFormDTO form = form();
        form.setDetails(List.of(new OrderDetailDTO().setItemId(1L).setSkuId(101L).setNum(2),
                new OrderDetailDTO().setItemId(1L).setSkuId(102L).setNum(1)));
        CountingOrderService service = service();

        assertEquals(901L, service.createOrder(form));
        assertEquals(3700, service.saved.getTotalFee());
        verify(service.details).saveBatch(argThat(rows -> {
            List<OrderDetail> lines = List.copyOf(rows);
            return lines.size() == 2
                    && lines.get(0).getSkuId().equals(101L) && lines.get(0).getPrice().equals(1000)
                    && lines.get(1).getSkuId().equals(102L) && lines.get(1).getPrice().equals(1700);
        }));
        assertEquals("SKU",service.saved.getInventoryMode());
        verify(itemClient).executeInventory(argThat(command -> command.getLines().size()==2));
        verify(itemClient,org.mockito.Mockito.never()).deductStock(org.mockito.ArgumentMatchers.anyList());
    }

    private CountingOrderService service() {
        CountingOrderService result = new CountingOrderService(itemClient);
        ReflectionTestUtils.setField(result, "skuClient", skuClient);
        ReflectionTestUtils.setField(result, "inventoryRecovery", mock(InventoryRecoveryService.class));
        ReflectionTestUtils.setField(result, "storeOperatingGuard", mock(TradeStoreOperatingGuard.class));
        InventoryCommandResultDTO receipt=new InventoryCommandResultDTO();
        receipt.setOperationId(1L); receipt.setStatus("SUCCEEDED");
        when(itemClient.executeInventory(org.mockito.ArgumentMatchers.any())).thenReturn(receipt);
        return result;
    }

    private OrderFormDTO form() {
        OrderFormDTO form = new OrderFormDTO();
        form.setPaymentType(3);
        form.setDetails(List.of(new OrderDetailDTO().setItemId(1L).setSkuId(101L).setNum(1)));
        return form;
    }

    private static ItemDTO item(int status, int itemType) {
        ItemDTO item = new ItemDTO();
        item.setId(1L);
        item.setName("test product");
        item.setPrice(9999);
        item.setStock(10);
        item.setStatus(status);
        item.setItemType(itemType);
        return item;
    }

    private static SkuDTO sku(Long id, Long spuId) {
        SkuDTO sku = new SkuDTO();
        sku.setId(id);
        sku.setSpuId(spuId);
        sku.setName("test sku");
        sku.setPrice(1000);
        sku.setStock(10);
        sku.setStatus(1);
        sku.setRevision(0L);
        return sku;
    }

    private static final class CountingOrderService extends OrderServiceImpl {
        private boolean orderSaved;
        private Order saved;
        private final IOrderDetailService details;

        private CountingOrderService(ItemClient itemClient) {
            this(itemClient, mock(IOrderDetailService.class));
        }

        private CountingOrderService(ItemClient itemClient, IOrderDetailService details) {
            super(itemClient, mock(UserClient.class), details, mock(RabbitMqHelper.class),
                    mock(UserCouponMapper.class), mock(CouponMapper.class), mock(SeckillItemMapper.class),
                    mock(SeckillCouponMapper.class), mock(ICouponService.class), mock(IOrderLogisticsService.class),
                    mock(StringRedisTemplate.class));
            this.details = details;
        }

        @Override
        public boolean save(Order order) {
            orderSaved = true;
            saved = order;
            order.setId(901L);
            return true;
        }
    }
}
