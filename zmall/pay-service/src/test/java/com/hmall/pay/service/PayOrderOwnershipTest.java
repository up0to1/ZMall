package com.hmall.pay.service;

import com.hmall.api.client.TradeClient;
import com.hmall.api.client.UserClient;
import com.hmall.api.vo.MerchantOrderVO;
import com.hmall.common.exception.BizIllegalException;
import com.hmall.common.utils.RabbitMqHelper;
import com.hmall.common.utils.UserContext;
import com.hmall.pay.domain.dto.PayApplyDTO;
import com.hmall.pay.domain.dto.PayOrderFormDTO;
import com.hmall.pay.domain.po.PayOrder;
import com.hmall.pay.enums.PayStatus;
import com.hmall.pay.mapper.PayOrderMapper;
import com.hmall.pay.service.impl.PayOrderServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PayOrderOwnershipTest {
    private final PayOrderMapper mapper = mock(PayOrderMapper.class);
    private final UserClient userClient = mock(UserClient.class);
    private final TradeClient tradeClient = mock(TradeClient.class);
    private final RabbitMqHelper rabbitMq = mock(RabbitMqHelper.class);
    private final PayOrderServiceImpl service = new PayOrderServiceImpl(userClient, tradeClient, rabbitMq);

    PayOrderOwnershipTest() {
        ReflectionTestUtils.setField(service, "baseMapper", mapper);
    }

    @AfterEach
    void clearUser() {
        UserContext.removeUser();
    }

    @Test
    void cannotCreatePaymentForAnotherAccountsTradeOrder() {
        UserContext.setUser(41L);
        when(tradeClient.queryOrderById(900L)).thenReturn(new MerchantOrderVO().setId(900L).setUserId(99L));
        PayApplyDTO apply = PayApplyDTO.builder().bizOrderNo(900L).amount(1200).payType(5)
                .payChannelCode("balance").orderInfo("item").build();

        assertThrows(BizIllegalException.class, () -> service.applyPayOrder(apply));

        verify(mapper, never()).insert(any(PayOrder.class));
    }

    @Test
    void cannotChoosePaymentAmountDifferentFromTheTradeOrder() {
        UserContext.setUser(41L);
        when(tradeClient.queryOrderById(900L)).thenReturn(new MerchantOrderVO().setId(900L)
                .setUserId(41L).setTotalFee(1200));
        PayApplyDTO apply = PayApplyDTO.builder().bizOrderNo(900L).amount(1).payType(5)
                .payChannelCode("balance").orderInfo("item").build();

        assertThrows(BizIllegalException.class, () -> service.applyPayOrder(apply));

        verify(mapper, never()).insert(any(PayOrder.class));
    }

    @Test
    void cannotPayAnotherAccountsPaymentOrderEvenIfCurrentUserHasEnoughBalance() {
        UserContext.setUser(41L);
        when(mapper.selectById(700L)).thenReturn(new PayOrder().setId(700L).setBizOrderNo(900L)
                .setBizUserId(99L).setStatus(PayStatus.WAIT_BUYER_PAY.getValue()).setAmount(1200));
        PayOrderFormDTO form = PayOrderFormDTO.builder().id(700L).pw("password").build();

        assertThrows(BizIllegalException.class, () -> service.tryPayOrderByBalance(form));

        verify(userClient, never()).deductMoney(any());
        verify(rabbitMq, never()).sendMessageWithConfirm(any(), any(), any(), anyInt());
    }

    @Test
    void cannotPayWhenPaymentOrderDoesNotExist() {
        UserContext.setUser(41L);
        when(mapper.selectById(700L)).thenReturn(null);
        PayOrderFormDTO form = PayOrderFormDTO.builder().id(700L).pw("password").build();

        assertThrows(BizIllegalException.class, () -> service.tryPayOrderByBalance(form));

        verify(userClient, never()).deductMoney(any());
    }

    @Test
    void cannotReadPaymentOrderWithoutAuthenticatedSourceAccount() {
        PayOrderFormDTO form = PayOrderFormDTO.builder().id(700L).pw("password").build();

        assertThrows(BizIllegalException.class, () -> service.tryPayOrderByBalance(form));

        verify(mapper, never()).selectById(any());
        verify(userClient, never()).deductMoney(any());
    }

    @Test
    void cannotCreatePaymentWithoutAuthenticatedSourceAccount() {
        PayApplyDTO apply = PayApplyDTO.builder().bizOrderNo(900L).amount(1200).payType(5)
                .payChannelCode("balance").orderInfo("item").build();

        assertThrows(BizIllegalException.class, () -> service.applyPayOrder(apply));

        verify(tradeClient, never()).queryOrderById(any());
    }
}
