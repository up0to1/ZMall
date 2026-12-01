package com.hmall.user.service.impl;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.hmall.common.config.JwtProperties;
import com.hmall.common.config.JwtTool;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.api.dto.WalletRefundDTO;
import com.hmall.api.dto.WalletRechargeDTO;
import com.hmall.user.domain.dto.RegisterFormDTO;
import com.hmall.user.domain.dto.LoginFormDTO;
import com.hmall.user.domain.po.UserBalanceLedger;
import com.hmall.user.domain.po.User;
import com.hmall.user.enums.UserStatus;
import com.hmall.user.mapper.UserMapper;
import com.hmall.user.mapper.UserBalanceLedgerMapper;
import com.hmall.common.utils.UserContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class UserServiceRegistrationSecurityTest {

    @Mock
    private UserMapper userMapper;
    @Mock
    private UserBalanceLedgerMapper balanceLedgerMapper;
    @Mock
    private PasswordEncoder passwordEncoder;
    @Mock
    private JwtTool jwtTool;
    @Mock
    private JwtProperties jwtProperties;

    private UserServiceImpl userService;

    @BeforeEach
    void setUp() {
        userService = new UserServiceImpl(passwordEncoder, balanceLedgerMapper, jwtTool, jwtProperties);
        ReflectionTestUtils.setField(userService, "baseMapper", userMapper);
    }

    @AfterEach
    void clearUserContext() {
        UserContext.removeUser();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2, 3, 99})
    @NullSource
    void publicRegistrationCannotCreateBusinessOrMalformedRole(Integer role) {
        when(userMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        RegisterFormDTO request = requestWithRole(role);

        assertThrows(BadRequestException.class, () -> userService.register(request));

        verify(userMapper, never()).insert(any(User.class));
    }

    @Test
    void anonymousLedgerAnchorCannotLoginEvenIfItsStatusIsChanged() {
        when(userMapper.selectOne(any(Wrapper.class))).thenReturn(new User()
                .setId(0L).setUsername("__account_erasure__").setPassword("not-a-password-hash")
                .setStatus(UserStatus.NORMAL));
        LoginFormDTO request = new LoginFormDTO();
        request.setUsername("__account_erasure__");
        request.setPassword("anything");

        assertThrows(ForbiddenException.class, () -> userService.login(request));

        verify(passwordEncoder, never()).matches(any(CharSequence.class), any(String.class));
        verifyNoInteractions(jwtTool);
    }

    @ParameterizedTest
    @MethodSource("invalidAmounts")
    void walletDebitRejectsNonPositiveAmountBeforeReadingOrUpdatingTheWallet(Integer amount) {
        assertThrows(BadRequestException.class, () -> userService.deductMoney("password", amount, 991L));

        verify(userMapper, never()).selectById(any());
        verify(userMapper, never()).updateMoney(any(), any());
    }

    private static Stream<Integer> invalidAmounts() {
        return Stream.of(null, 0, -1, Integer.MIN_VALUE);
    }

    @Test
    void walletDebitCreatesOneAuditableEntryAndRetryWithSamePaymentDoesNotDebitAgain() {
        Long userId = 812L;
        Long payOrderId = 991L;
        String businessKey = "pay:991:debit";
        User user = new User().setId(userId).setPassword("encoded-password").setBalance(1500);
        UserBalanceLedger[] savedLedger = new UserBalanceLedger[1];
        UserContext.setUser(userId);
        when(userMapper.selectByIdForUpdate(userId)).thenReturn(user);
        when(passwordEncoder.matches("valid-password", "encoded-password")).thenReturn(true);
        when(balanceLedgerMapper.selectByBusinessKeyForUpdate(businessKey))
                .thenAnswer(invocation -> savedLedger[0]);
        when(userMapper.updateMoney(userId, 500)).thenAnswer(invocation -> {
            user.setBalance(user.getBalance() - 500);
            return 1;
        });
        when(balanceLedgerMapper.insertLedgerEntry(any(UserBalanceLedger.class))).thenAnswer(invocation -> {
            savedLedger[0] = invocation.getArgument(0);
            return 1;
        });

        userService.deductMoney("valid-password", 500, payOrderId);
        userService.deductMoney("valid-password", 500, payOrderId);

        assertEquals(1000, user.getBalance());
        assertEquals("DEBIT", savedLedger[0].getOperationType());
        assertEquals(userId, savedLedger[0].getUserId());
        assertEquals(payOrderId, savedLedger[0].getPayOrderId());
        assertEquals(500L, savedLedger[0].getAmount());
        assertEquals(-500L, savedLedger[0].getDelta());
        assertEquals(1500L, savedLedger[0].getBeforeBalance());
        assertEquals(1000L, savedLedger[0].getAfterBalance());
        assertEquals(64, savedLedger[0].getRequestHash().length());
        verify(userMapper, times(1)).updateMoney(userId, 500);
        verify(balanceLedgerMapper, times(1)).insertLedgerEntry(any(UserBalanceLedger.class));

        savedLedger[0].setId(7001L);
        var evidence = userService.queryDebitEvidence(userId, payOrderId, 500);
        assertEquals("CONFIRMED", evidence.getOutcome());
        assertEquals(7001L, evidence.getLedgerEntryId());
        assertEquals(userId, evidence.getUserId());
        assertEquals(payOrderId, evidence.getPayOrderId());
        assertEquals(500L, evidence.getAmount());
    }

    @Test
    void missingDebitEvidenceLocksTheWalletBeforeReturningNotFound() {
        Long userId = 812L;
        when(userMapper.selectByIdForUpdate(userId)).thenReturn(new User().setId(userId).setBalance(1500));
        when(balanceLedgerMapper.selectByBusinessKeyForUpdate("pay:991:debit")).thenReturn(null);

        var evidence = userService.queryDebitEvidence(userId, 991L, 500);

        assertEquals("NOT_FOUND", evidence.getOutcome());
        var calls = inOrder(userMapper, balanceLedgerMapper);
        calls.verify(userMapper).selectByIdForUpdate(userId);
        calls.verify(balanceLedgerMapper).selectByBusinessKeyForUpdate("pay:991:debit");
    }

    @Test
    void creditsPurchaseUsesStableWalletLedgerKeyAndRejectsChangedRetry() {
        Long userId = 812L;
        String payOrderNo = "credits-order-42";
        String businessKey = "credits:" + payOrderNo + ":debit";
        User user = new User().setId(userId).setBalance(1500);
        UserBalanceLedger[] savedLedger = new UserBalanceLedger[1];
        when(userMapper.selectByIdForUpdate(userId)).thenReturn(user);
        when(balanceLedgerMapper.selectByBusinessKeyForUpdate(businessKey))
                .thenAnswer(invocation -> savedLedger[0]);
        when(userMapper.updateMoney(userId, 500)).thenAnswer(invocation -> {
            user.setBalance(user.getBalance() - 500);
            return 1;
        });
        when(balanceLedgerMapper.insertLedgerEntry(any(UserBalanceLedger.class))).thenAnswer(invocation -> {
            savedLedger[0] = invocation.getArgument(0);
            return 1;
        });

        userService.debitForCreditsPurchase(userId, 500, payOrderNo);
        userService.debitForCreditsPurchase(userId, 500, payOrderNo);

        assertEquals(1000, user.getBalance());
        assertEquals("CREDIT_PURCHASE", savedLedger[0].getOperationType());
        assertEquals(businessKey, savedLedger[0].getBusinessKey());
        assertEquals(payOrderNo, savedLedger[0].getCorrelationId());
        assertEquals(-500L, savedLedger[0].getDelta());
        assertThrows(BadRequestException.class,
                () -> userService.debitForCreditsPurchase(userId, 400, payOrderNo));
        verify(userMapper, times(1)).updateMoney(userId, 500);
        verify(balanceLedgerMapper, times(1)).insertLedgerEntry(any(UserBalanceLedger.class));
    }

    @Test
    void walletRefundReferencesOriginalDebitAndIsIdempotentByRefundKey() {
        Long userId = 812L;
        Long payOrderId = 991L;
        Long debitLedgerId = 700L;
        String refundBusinessKey = "refund:991:order:1001:full";
        User user = new User().setId(userId).setBalance(1000);
        UserBalanceLedger debit = new UserBalanceLedger().setId(debitLedgerId).setUserId(userId)
                .setBusinessKey("pay:991:debit").setOperationType("DEBIT").setPayOrderId(payOrderId)
                .setAmount(500L).setDelta(-500L);
        UserBalanceLedger[] refund = new UserBalanceLedger[1];
        when(userMapper.selectByIdForUpdate(userId)).thenReturn(user);
        when(balanceLedgerMapper.selectByBusinessKeyForUpdate("pay:991:debit")).thenReturn(debit);
        when(balanceLedgerMapper.selectByBusinessKeyForUpdate(refundBusinessKey))
                .thenAnswer(invocation -> refund[0]);
        when(balanceLedgerMapper.selectRefundTotalByOriginalLedgerId(debitLedgerId)).thenReturn(0L);
        when(userMapper.increaseMoney(userId, 300)).thenAnswer(invocation -> {
            user.setBalance(user.getBalance() + 300);
            return 1;
        });
        when(balanceLedgerMapper.insertLedgerEntry(any(UserBalanceLedger.class))).thenAnswer(invocation -> {
            refund[0] = invocation.getArgument(0);
            refund[0].setId(701L);
            return 1;
        });
        WalletRefundDTO command = new WalletRefundDTO();
        command.setUserId(userId);
        command.setPayOrderId(payOrderId);
        command.setAmount(300);
        command.setRefundKey("order:1001:full");

        userService.refundWallet(command);
        userService.refundWallet(command);

        assertEquals(1300, user.getBalance());
        assertEquals("REFUND", refund[0].getOperationType());
        assertEquals(debitLedgerId, refund[0].getOriginalLedgerId());
        assertEquals(300L, refund[0].getDelta());
        assertEquals(701L, refund[0].getId());
        verify(userMapper, times(1)).increaseMoney(userId, 300);
        verify(balanceLedgerMapper, times(1)).insertLedgerEntry(any(UserBalanceLedger.class));
    }

    @Test
    void simulatedWalletTopUpRequiresStableKeyAndWritesOneRechargeLedgerEntry() {
        Long userId = 812L;
        String businessKey = "sim-recharge:812:topup-42";
        User user = new User().setId(userId).setBalance(1000);
        UserBalanceLedger[] savedLedger = new UserBalanceLedger[1];
        when(userMapper.selectByIdForUpdate(userId)).thenReturn(user);
        when(balanceLedgerMapper.selectByBusinessKeyForUpdate(businessKey))
                .thenAnswer(invocation -> savedLedger[0]);
        when(userMapper.increaseMoney(userId, 500)).thenAnswer(invocation -> {
            user.setBalance(user.getBalance() + 500);
            return 1;
        });
        when(balanceLedgerMapper.insertLedgerEntry(any(UserBalanceLedger.class))).thenAnswer(invocation -> {
            savedLedger[0] = invocation.getArgument(0);
            return 1;
        });
        WalletRechargeDTO command = new WalletRechargeDTO();
        command.setAmount(500);
        command.setRechargeKey("topup-42");

        userService.rechargeWalletForSimulation(userId, command);
        userService.rechargeWalletForSimulation(userId, command);

        assertEquals(1500, user.getBalance());
        assertEquals("RECHARGE", savedLedger[0].getOperationType());
        assertEquals(500L, savedLedger[0].getDelta());
        assertEquals(1000L, savedLedger[0].getBeforeBalance());
        assertEquals(1500L, savedLedger[0].getAfterBalance());
        verify(userMapper, times(1)).increaseMoney(userId, 500);
        verify(balanceLedgerMapper, times(1)).insertLedgerEntry(any(UserBalanceLedger.class));
    }

    @Test
    void omittedRoleRegistersConsumerAndNeverCreatesManagerAuthority() {
        when(userMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        RegisterFormDTO request = new RegisterFormDTO();
        request.setUsername("new-consumer");
        request.setPassword("valid-password");
        when(passwordEncoder.encode("valid-password")).thenReturn("encoded-password");
        when(jwtProperties.getTokenTTL()).thenReturn(Duration.ofMinutes(30));
        doAnswer(invocation -> {
            User user = invocation.getArgument(0);
            user.setId(812L);
            return 1;
        }).when(userMapper).insert(any(User.class));
        when(jwtTool.createToken(812L, 1, Duration.ofMinutes(30))).thenReturn("consumer-token");

        userService.register(request);

        verify(userMapper).insert(org.mockito.ArgumentMatchers.argThat(user ->
                Integer.valueOf(1).equals(user.getRole()) && user.getId().equals(812L)));
        verify(jwtTool).createToken(812L, 1, Duration.ofMinutes(30));
        verify(userMapper, never()).insert(org.mockito.ArgumentMatchers.argThat(user ->
                user.getRole() != null && user.getRole() != 1));
    }

    private RegisterFormDTO requestWithRole(Integer role) {
        RegisterFormDTO request = new RegisterFormDTO();
        request.setUsername("new-consumer");
        request.setPassword("valid-password");
        request.setRole(role);
        return request;
    }
}
