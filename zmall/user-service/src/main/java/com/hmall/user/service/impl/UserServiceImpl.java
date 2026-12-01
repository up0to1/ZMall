package com.hmall.user.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.exception.BizIllegalException;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.common.utils.UserContext;

import com.hmall.common.config.JwtProperties;
import com.hmall.common.config.JwtTool;
import com.hmall.user.domain.dto.LoginFormDTO;
import com.hmall.user.domain.dto.RegisterFormDTO;
import com.hmall.user.domain.po.User;
import com.hmall.user.domain.vo.UserLoginVO;
import com.hmall.user.enums.UserStatus;

import java.time.LocalDateTime;
import com.hmall.user.mapper.UserMapper;
import com.hmall.user.mapper.UserBalanceLedgerMapper;
import com.hmall.user.domain.po.UserBalanceLedger;
import com.hmall.api.dto.WalletDebitEvidenceDTO;
import com.hmall.api.dto.WalletRefundDTO;
import com.hmall.api.dto.WalletRechargeDTO;
import com.hmall.user.service.IUserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.Assert;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;

/**
 * <p>
 * 用户表 服务实现类
 * </p>
 *
 * @author 虎哥
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserServiceImpl extends ServiceImpl<UserMapper, User> implements IUserService {
    private static final long ANONYMOUS_USER_ID = 0L;

    private final PasswordEncoder passwordEncoder;

    private final UserBalanceLedgerMapper balanceLedgerMapper;

    private final JwtTool jwtTool;

    private final JwtProperties jwtProperties;

    @Override
    public UserLoginVO login(LoginFormDTO loginDTO) {
        // 1.数据校验
        String username = loginDTO.getUsername();
        String password = loginDTO.getPassword();
        // 2.根据用户名或手机号查询
        User user = lambdaQuery().eq(User::getUsername, username).one();
        Assert.notNull(user, "用户名错误");
        if (user.getId() != null && user.getId() == ANONYMOUS_USER_ID) {
            throw new ForbiddenException("匿名审计主体不可登录");
        }
        // 3.校验是否禁用
        if (user.getStatus() == UserStatus.FROZEN) {
            throw new ForbiddenException("用户被冻结");
        }
        // 4.校验密码
        if (!passwordEncoder.matches(password, user.getPassword())) {
            throw new BadRequestException("用户名或密码错误");
        }
        // 5.生成TOKEN
        String token = jwtTool.createToken(user.getId(), user.getRole(), jwtProperties.getTokenTTL());
        // 6.封装VO返回
        UserLoginVO vo = new UserLoginVO();
        vo.setId(user.getId());
        vo.setUserId(user.getId());
        vo.setUsername(user.getUsername());
        vo.setBalance(user.getBalance());
        vo.setRole(user.getRole());
        vo.setToken(token);
        return vo;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deductMoney(String pw, Integer totalFee, Long payOrderId) {
        if (totalFee == null || totalFee <= 0) {
            throw new BadRequestException("扣款金额必须大于0");
        }
        if (payOrderId == null || payOrderId <= 0) {
            throw new BadRequestException("支付单号无效");
        }
        Long userId = UserContext.getUser();
        if (userId == null || userId <= 0) {
            throw new BizIllegalException("请先登录");
        }
        log.info("开始扣款");
        // Lock the wallet first so same-user debits and retries observe a serial balance history.
        User user = baseMapper.selectByIdForUpdate(userId);
        if(user == null || !passwordEncoder.matches(pw, user.getPassword())){
            // 密码错误
            throw new BizIllegalException("用户密码错误");
        }
        if (user.getBalance() == null || user.getBalance() < 0) {
            throw new BizIllegalException("用户余额异常，扣款未执行");
        }

        String businessKey = "pay:" + payOrderId + ":debit";
        String requestHash = debitRequestHash(userId, payOrderId, totalFee);
        UserBalanceLedger existing = balanceLedgerMapper.selectByBusinessKeyForUpdate(businessKey);
        if (existing != null) {
            if (isSameDebit(existing, userId, payOrderId, totalFee, requestHash)) {
                log.info("扣款已存在，按幂等请求返回: payOrderId={}", payOrderId);
                return;
            }
            throw new BadRequestException("支付扣款业务键冲突，需核对流水");
        }

        long before = user.getBalance().longValue();
        long after = before - totalFee;
        if (after < 0) {
            throw new BizIllegalException("扣款失败，余额不足！");
        }
        // 2.扣款和成功流水在同一本地事务；任一失败都会回滚。
        int rows = baseMapper.updateMoney(userId, totalFee);
        if (rows == 0) {
            throw new BizIllegalException("扣款失败，余额不足！");
        }
        UserBalanceLedger entry = new UserBalanceLedger()
                .setUserId(userId)
                .setBusinessKey(businessKey)
                .setOperationType("DEBIT")
                .setPayOrderId(payOrderId)
                .setAmount(totalFee.longValue())
                .setDelta(-totalFee.longValue())
                .setBeforeBalance(before)
                .setAfterBalance(after)
                .setRequestHash(requestHash)
                .setActorUserId(userId)
                .setCorrelationId(businessKey);
        if (balanceLedgerMapper.insertLedgerEntry(entry) != 1) {
            throw new BizIllegalException("余额流水写入失败，扣款事务已回滚");
        }
        log.info("扣款成功");
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void debitForCreditsPurchase(Long userId, Integer amountFen, String payOrderNo) {
        if (userId == null || userId <= 0 || amountFen == null || amountFen <= 0
                || payOrderNo == null || !payOrderNo.matches("[A-Za-z0-9:_-]{1,100}")) {
            throw new BadRequestException("AI Credits 钱包扣款参数无效");
        }
        User user = baseMapper.selectByIdForUpdate(userId);
        if (user == null || user.getBalance() == null || user.getBalance() < 0) {
            throw new BadRequestException("用户钱包不存在或余额异常");
        }
        String businessKey = "credits:" + payOrderNo + ":debit";
        String requestHash = walletRequestHash("CREDIT_PURCHASE", userId, businessKey, amountFen);
        UserBalanceLedger existing = balanceLedgerMapper.selectByBusinessKeyForUpdate(businessKey);
        if (existing != null) {
            if (isSameWalletDebit(existing, "CREDIT_PURCHASE", userId, null,
                    amountFen, businessKey, requestHash)) {
                return;
            }
            throw new BadRequestException("AI Credits 扣款业务键冲突，需核对流水");
        }

        long before = user.getBalance().longValue();
        long after = before - amountFen;
        if (after < 0) {
            throw new BizIllegalException("钱包余额不足");
        }
        if (baseMapper.updateMoney(userId, amountFen) == 0) {
            throw new BizIllegalException("钱包余额不足");
        }
        UserBalanceLedger entry = new UserBalanceLedger()
                .setUserId(userId)
                .setBusinessKey(businessKey)
                .setOperationType("CREDIT_PURCHASE")
                .setAmount(amountFen.longValue())
                .setDelta(-amountFen.longValue())
                .setBeforeBalance(before)
                .setAfterBalance(after)
                .setRequestHash(requestHash)
                .setActorUserId(userId)
                .setCorrelationId(payOrderNo);
        if (balanceLedgerMapper.insertLedgerEntry(entry) != 1) {
            throw new BizIllegalException("AI Credits 扣款流水写入失败，事务已回滚");
        }
    }

    private boolean isSameDebit(UserBalanceLedger entry, Long userId, Long payOrderId,
                                Integer amount, String requestHash) {
        return userId.equals(entry.getUserId())
                && "DEBIT".equals(entry.getOperationType())
                && payOrderId.equals(entry.getPayOrderId())
                && Objects.equals(amount.longValue(), entry.getAmount())
                && Objects.equals(-amount.longValue(), entry.getDelta())
                && entry.getBeforeBalance() != null
                && entry.getAfterBalance() != null
                && Objects.equals(entry.getAfterBalance(), entry.getBeforeBalance() - amount.longValue())
                && requestHash.equals(entry.getRequestHash());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public WalletDebitEvidenceDTO queryDebitEvidence(Long userId, Long payOrderId, Integer expectedAmount) {
        if (userId == null || userId <= 0 || payOrderId == null || payOrderId <= 0
                || expectedAmount == null || expectedAmount <= 0) {
            throw new BadRequestException("扣款查证参数无效");
        }
        // Serializes a NOT_FOUND result with any debit transaction for this wallet. A caller
        // may only treat absence as authoritative after this row lock has been acquired.
        User account = baseMapper.selectByIdForUpdate(userId);
        if (account == null) {
            throw new BadRequestException("用户账户不存在，扣款结果无法查证");
        }
        String businessKey = "pay:" + payOrderId + ":debit";
        UserBalanceLedger entry = balanceLedgerMapper.selectByBusinessKeyForUpdate(businessKey);
        WalletDebitEvidenceDTO evidence = new WalletDebitEvidenceDTO();
        if (entry == null) {
            evidence.setOutcome("NOT_FOUND");
            evidence.setUserId(userId);
            evidence.setPayOrderId(payOrderId);
            evidence.setAmount(expectedAmount.longValue());
            return evidence;
        }
        boolean confirmed = isSameDebit(entry, userId, payOrderId, expectedAmount,
                debitRequestHash(userId, payOrderId, expectedAmount));
        evidence.setOutcome(confirmed ? "CONFIRMED" : "CONFLICT");
        if (confirmed) evidence.setRefundedAmount(balanceLedgerMapper.selectRefundTotalByOriginalLedgerId(entry.getId()));
        evidence.setLedgerEntryId(entry.getId());
        evidence.setUserId(entry.getUserId());
        evidence.setPayOrderId(entry.getPayOrderId());
        evidence.setAmount(entry.getAmount());
        evidence.setDelta(entry.getDelta());
        evidence.setBeforeBalance(entry.getBeforeBalance());
        evidence.setAfterBalance(entry.getAfterBalance());
        return evidence;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void refundWallet(WalletRefundDTO refund) {
        if (refund == null || refund.getUserId() == null || refund.getUserId() <= 0
                || refund.getPayOrderId() == null || refund.getPayOrderId() <= 0
                || refund.getAmount() == null || refund.getAmount() <= 0
                || refund.getRefundKey() == null
                || !refund.getRefundKey().matches("[A-Za-z0-9:_-]{1,96}")) {
            throw new BadRequestException("退款业务参数无效");
        }
        Long userId = refund.getUserId();
        Long payOrderId = refund.getPayOrderId();
        Integer amount = refund.getAmount();
        User account = baseMapper.selectByIdForUpdate(userId);
        if (account == null || account.getBalance() == null || account.getBalance() < 0) {
            throw new BadRequestException("退款账户不存在或余额异常");
        }

        UserBalanceLedger original = balanceLedgerMapper.selectByBusinessKeyForUpdate("pay:" + payOrderId + ":debit");
        if (original == null || !"DEBIT".equals(original.getOperationType())
                || !userId.equals(original.getUserId()) || !payOrderId.equals(original.getPayOrderId())
                || original.getId() == null || original.getAmount() == null || original.getAmount() <= 0) {
            throw new BadRequestException("找不到与本用户及支付单匹配的原扣款流水，拒绝退款");
        }

        String businessKey = "refund:" + payOrderId + ":" + refund.getRefundKey();
        String requestHash = walletRequestHash("REFUND:" + original.getId(), userId, businessKey, amount);
        UserBalanceLedger existing = balanceLedgerMapper.selectByBusinessKeyForUpdate(businessKey);
        if (existing != null) {
            if (isSameRefund(existing, userId, payOrderId, original.getId(), amount, businessKey, requestHash)) {
                return;
            }
            throw new BadRequestException("退款业务键与已有流水内容不一致，需人工核对");
        }

        // The locked wallet row serializes all refunds for this account before reading the aggregate.
        Long alreadyRefunded = balanceLedgerMapper.selectRefundTotalByOriginalLedgerId(original.getId());
        long refundTotal = alreadyRefunded == null ? 0L : alreadyRefunded;
        if (refundTotal + amount.longValue() > original.getAmount()) {
            throw new BadRequestException("累计退款金额超过原扣款金额");
        }
        long before = account.getBalance().longValue();
        long after = before + amount.longValue();
        if (after > Integer.MAX_VALUE || baseMapper.increaseMoney(userId, amount) != 1) {
            throw new BadRequestException("退款金额超出钱包余额范围，未入账");
        }
        UserBalanceLedger entry = new UserBalanceLedger()
                .setUserId(userId)
                .setBusinessKey(businessKey)
                .setOperationType("REFUND")
                .setPayOrderId(payOrderId)
                .setOriginalLedgerId(original.getId())
                .setAmount(amount.longValue())
                .setDelta(amount.longValue())
                .setBeforeBalance(before)
                .setAfterBalance(after)
                .setRequestHash(requestHash)
                .setActorUserId(refund.getActorUserId())
                .setCorrelationId(refund.getRefundKey());
        if (balanceLedgerMapper.insertLedgerEntry(entry) != 1) {
            throw new BizIllegalException("退款流水写入失败，余额更新事务已回滚");
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void rechargeWalletForSimulation(Long userId, WalletRechargeDTO recharge) {
        if (userId == null || userId <= 0 || recharge == null
                || recharge.getAmount() == null || recharge.getAmount() <= 0
                || recharge.getRechargeKey() == null
                || !recharge.getRechargeKey().matches("[A-Za-z0-9:_-]{1,80}")) {
            throw new BadRequestException("模拟充值参数无效");
        }
        User account = baseMapper.selectByIdForUpdate(userId);
        if (account == null || account.getBalance() == null || account.getBalance() < 0) {
            throw new BadRequestException("用户钱包不存在或余额异常");
        }
        String businessKey = "sim-recharge:" + userId + ":" + recharge.getRechargeKey();
        String requestHash = walletRequestHash("RECHARGE", userId, businessKey, recharge.getAmount());
        UserBalanceLedger existing = balanceLedgerMapper.selectByBusinessKeyForUpdate(businessKey);
        if (existing != null) {
            if (isSameCredit(existing, userId, recharge.getAmount(), businessKey, requestHash)) {
                return;
            }
            throw new BadRequestException("模拟充值幂等键冲突，需核对流水");
        }
        long before = account.getBalance().longValue();
        long after = before + recharge.getAmount().longValue();
        if (after > Integer.MAX_VALUE || baseMapper.increaseMoney(userId, recharge.getAmount()) != 1) {
            throw new BadRequestException("模拟充值金额超出钱包余额范围");
        }
        UserBalanceLedger entry = new UserBalanceLedger()
                .setUserId(userId)
                .setBusinessKey(businessKey)
                .setOperationType("RECHARGE")
                .setAmount(recharge.getAmount().longValue())
                .setDelta(recharge.getAmount().longValue())
                .setBeforeBalance(before)
                .setAfterBalance(after)
                .setRequestHash(requestHash)
                .setActorUserId(userId)
                .setCorrelationId(recharge.getRechargeKey());
        if (balanceLedgerMapper.insertLedgerEntry(entry) != 1) {
            throw new BizIllegalException("模拟充值流水写入失败，钱包事务已回滚");
        }
    }

    private String debitRequestHash(Long userId, Long payOrderId, Integer amount) {
        return walletRequestHash("DEBIT", userId, "pay:" + payOrderId + ":debit", amount);
    }

    private String walletRequestHash(String operationType, Long userId, String businessKey, Integer amount) {
        String canonical = operationType + "\n" + userId + "\n" + businessKey + "\n" + amount;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) hex.append(String.format("%02x", value & 0xff));
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private boolean isSameWalletDebit(UserBalanceLedger entry, String operationType, Long userId,
                                      Long payOrderId, Integer amount, String businessKey,
                                      String requestHash) {
        return userId.equals(entry.getUserId())
                && operationType.equals(entry.getOperationType())
                && Objects.equals(payOrderId, entry.getPayOrderId())
                && businessKey.equals(entry.getBusinessKey())
                && Objects.equals(amount.longValue(), entry.getAmount())
                && Objects.equals(-amount.longValue(), entry.getDelta())
                && entry.getBeforeBalance() != null
                && entry.getAfterBalance() != null
                && Objects.equals(entry.getAfterBalance(), entry.getBeforeBalance() - amount.longValue())
                && requestHash.equals(entry.getRequestHash());
    }

    private boolean isSameRefund(UserBalanceLedger entry, Long userId, Long payOrderId, Long originalLedgerId,
                                 Integer amount, String businessKey, String requestHash) {
        return userId.equals(entry.getUserId())
                && "REFUND".equals(entry.getOperationType())
                && payOrderId.equals(entry.getPayOrderId())
                && originalLedgerId.equals(entry.getOriginalLedgerId())
                && businessKey.equals(entry.getBusinessKey())
                && Objects.equals(amount.longValue(), entry.getAmount())
                && Objects.equals(amount.longValue(), entry.getDelta())
                && entry.getBeforeBalance() != null
                && entry.getAfterBalance() != null
                && Objects.equals(entry.getAfterBalance(), entry.getBeforeBalance() + amount.longValue())
                && requestHash.equals(entry.getRequestHash());
    }

    private boolean isSameCredit(UserBalanceLedger entry, Long userId, Integer amount,
                                 String businessKey, String requestHash) {
        return userId.equals(entry.getUserId())
                && "RECHARGE".equals(entry.getOperationType())
                && entry.getPayOrderId() == null
                && entry.getOriginalLedgerId() == null
                && businessKey.equals(entry.getBusinessKey())
                && Objects.equals(amount.longValue(), entry.getAmount())
                && Objects.equals(amount.longValue(), entry.getDelta())
                && entry.getBeforeBalance() != null
                && entry.getAfterBalance() != null
                && Objects.equals(entry.getAfterBalance(), entry.getBeforeBalance() + amount.longValue())
                && requestHash.equals(entry.getRequestHash());
    }

    @Override
    public UserLoginVO register(RegisterFormDTO registerFormDTO) {
        // 1.校验用户名是否已存在
        User existUser = lambdaQuery().eq(User::getUsername, registerFormDTO.getUsername()).one();
        if (existUser != null) {
            throw new BadRequestException("用户名已存在");
        }

        // 2. Public registration is consumer-only. The role field remains on the DTO for
        // backward-compatible clients, but it must never create business authority.
        Integer role = registerFormDTO.getRole();
        if (role == null || role != 1) {
            throw new BadRequestException("公开注册仅支持普通用户；商家权限必须通过受控的平台流程开通");
        }

        // 3.构建用户对象
        User user = new User();
        user.setUsername(registerFormDTO.getUsername());
        user.setPassword(passwordEncoder.encode(registerFormDTO.getPassword()));
        user.setPhone(registerFormDTO.getPhone());
        user.setStatus(UserStatus.NORMAL);
        user.setBalance(0);
        user.setRole(1);
        user.setCreateTime(LocalDateTime.now());
        user.setUpdateTime(LocalDateTime.now());

        // 4.保存
        save(user);
        log.info("用户注册成功: username={}, role=consumer", user.getUsername());

        // 5.生成TOKEN，自动登录
        String token = jwtTool.createToken(user.getId(), user.getRole(), jwtProperties.getTokenTTL());
        UserLoginVO vo = new UserLoginVO();
        vo.setId(user.getId());
        vo.setUserId(user.getId());
        vo.setUsername(user.getUsername());
        vo.setBalance(user.getBalance());
        vo.setRole(user.getRole());
        vo.setToken(token);
        return vo;
    }

    @Override
    public void changePassword(String oldPassword, String newPassword) {
        Long userId = UserContext.getUser();
        User user = getById(userId);
        Assert.notNull(user, "用户不存在");
        if (!passwordEncoder.matches(oldPassword, user.getPassword())) {
            throw new BadRequestException("原密码错误");
        }
        user.setPassword(passwordEncoder.encode(newPassword));
        updateById(user);
        log.info("用户修改密码成功: userId={}", userId);
    }
}
