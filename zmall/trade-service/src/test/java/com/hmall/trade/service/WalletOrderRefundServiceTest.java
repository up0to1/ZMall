package com.hmall.trade.service;

import com.hmall.api.client.PayClient;
import com.hmall.api.client.UserClient;
import com.hmall.api.dto.PayOrderDTO;
import com.hmall.api.dto.WalletRefundDTO;
import com.hmall.common.exception.BadRequestException;
import com.hmall.trade.domain.po.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WalletOrderRefundServiceTest {
    @Mock private PayClient payClient;
    @Mock private UserClient userClient;
    @InjectMocks private WalletOrderRefundService service;

    @Test
    void createsStableRefundCommandOnlyForConfirmedMatchingWalletPayment() {
        Order order = new Order().setId(1001L).setUserId(812L).setTotalFee(500);
        PayOrderDTO payment = new PayOrderDTO();
        payment.setId(991L);
        payment.setBizOrderNo(1001L);
        payment.setBizUserId(812L);
        payment.setAmount(500);
        payment.setStatus(3);
        payment.setPayType(5);
        payment.setBalanceEvidence("CONFIRMED");
        payment.setLedgerEntryId(700L);
        when(payClient.queryPayOrderByBizOrderNo(1001L)).thenReturn(payment);

        service.refund(order, 812L);

        ArgumentCaptor<WalletRefundDTO> command = ArgumentCaptor.forClass(WalletRefundDTO.class);
        verify(userClient).refundMoney(command.capture());
        assertEquals(812L, command.getValue().getUserId());
        assertEquals(991L, command.getValue().getPayOrderId());
        assertEquals(500, command.getValue().getAmount());
        assertEquals("order:1001:full", command.getValue().getRefundKey());
        assertEquals(812L, command.getValue().getActorUserId());
    }

    @Test
    void refusesExternalUnconfirmedOrMismatchedPaymentWithoutCreditingWallet() {
        Order order = new Order().setId(1001L).setUserId(812L).setTotalFee(500);
        PayOrderDTO payment = new PayOrderDTO();
        payment.setId(991L);
        payment.setBizOrderNo(1001L);
        payment.setBizUserId(812L);
        payment.setAmount(500);
        payment.setStatus(3);
        payment.setPayType(1);
        payment.setBalanceEvidence("LEGACY_UNVERIFIED");
        when(payClient.queryPayOrderByBizOrderNo(1001L)).thenReturn(payment);

        assertThrows(BadRequestException.class, () -> service.refund(order, 812L));

        verify(userClient, never()).refundMoney(org.mockito.ArgumentMatchers.any(WalletRefundDTO.class));
    }
    @Test
    void partialRefundVerifiesFullOriginalPaymentAndReplaysSamePackageKey() {
        Order order=new Order().setId(1001L).setUserId(812L).setTotalFee(500);
        PayOrderDTO payment=new PayOrderDTO();
        payment.setId(991L);payment.setBizOrderNo(1001L);payment.setBizUserId(812L);
        payment.setAmount(500);payment.setStatus(3);payment.setPayType(5);
        payment.setBalanceEvidence("CONFIRMED");payment.setLedgerEntryId(700L);
        when(payClient.queryPayOrderByBizOrderNo(1001L)).thenReturn(payment);
        service.refund(order,812L,149,"order:1001:package:9");
        service.refund(order,812L,149,"order:1001:package:9");
        ArgumentCaptor<WalletRefundDTO> commands=ArgumentCaptor.forClass(WalletRefundDTO.class);
        verify(userClient,org.mockito.Mockito.times(2)).refundMoney(commands.capture());
        for(WalletRefundDTO command:commands.getAllValues()){
            assertEquals(149,command.getAmount());assertEquals("order:1001:package:9",command.getRefundKey());
        }
        payment.setAmount(149);
        assertThrows(BadRequestException.class,()->service.refund(order,812L,149,"order:1001:package:9"));
    }

}
