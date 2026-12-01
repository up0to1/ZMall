package com.hmall.user.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.hmall.user.domain.dto.LoginFormDTO;
import com.hmall.user.domain.dto.RegisterFormDTO;
import com.hmall.user.domain.po.User;
import com.hmall.user.domain.vo.UserLoginVO;
import com.hmall.api.dto.WalletDebitEvidenceDTO;
import com.hmall.api.dto.WalletRefundDTO;
import com.hmall.api.dto.WalletRechargeDTO;

/**
 * <p>
 * 用户表 服务类
 * </p>
 *
 * @author 虎哥
 * @since 2023-05-05
 */
public interface IUserService extends IService<User> {

    UserLoginVO login(LoginFormDTO loginFormDTO);

    void deductMoney(String pw, Integer totalFee, Long payOrderId);

    void debitForCreditsPurchase(Long userId, Integer amountFen, String payOrderNo);

    void refundWallet(WalletRefundDTO refund);

    void rechargeWalletForSimulation(Long userId, WalletRechargeDTO recharge);

    WalletDebitEvidenceDTO queryDebitEvidence(Long userId, Long payOrderId, Integer expectedAmount);

    UserLoginVO register(RegisterFormDTO registerFormDTO);

    void changePassword(String oldPassword, String newPassword);
}
