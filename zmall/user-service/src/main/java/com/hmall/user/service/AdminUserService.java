package com.hmall.user.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hmall.api.client.CartClient;
import com.hmall.api.client.AiOutfitClient;
import com.hmall.api.client.ItemClient;
import com.hmall.api.client.PayClient;
import com.hmall.api.client.SocialClient;
import com.hmall.api.client.TradeClient;
import com.hmall.common.config.AuthTokenConstants;
import com.hmall.common.config.JwtProperties;
import com.hmall.common.domain.PageDTO;
import com.hmall.common.enums.UserRole;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.exception.CommonException;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.common.service.FileStorageStrategy;
import com.hmall.user.domain.dto.AdminUserCreateFormDTO;
import com.hmall.user.domain.dto.AdminUserUpdateFormDTO;
import com.hmall.user.domain.po.User;
import com.hmall.user.domain.vo.AdminUserVO;
import com.hmall.user.enums.UserStatus;
import com.hmall.user.mapper.UserMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** Platform-only user administration. The gateway verifies the signed role-3 JWT. */
@Service
@RequiredArgsConstructor
public class AdminUserService {
    private static final long ANONYMOUS_USER_ID = 0L;

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    private final JwtProperties jwtProperties;
    private final FileStorageStrategy fileStorageStrategy;
    private final CartClient cartClient;
    private final TradeClient tradeClient;
    private final PayClient payClient;
    private final SocialClient socialClient;
    private final ItemClient itemClient;
    private final AiOutfitClient aiOutfitClient;

    public PageDTO<AdminUserVO> page(int pageNo, int pageSize, String keyword, Integer role, Integer status) {
        if (pageNo < 1 || pageSize < 1 || pageSize > 200) {
            throw new BadRequestException("分页参数无效");
        }
        UserStatus targetStatus = status == null ? null : UserStatus.of(status);
        LambdaQueryWrapper<User> query = new LambdaQueryWrapper<User>()
                .gt(User::getId, ANONYMOUS_USER_ID)
                .and(StringUtils.hasText(keyword), w -> w.like(User::getUsername, keyword.trim())
                        .or().like(User::getPhone, keyword.trim()))
                .eq(role != null, User::getRole, role)
                .eq(targetStatus != null, User::getStatus, targetStatus)
                .orderByDesc(User::getId);
        Page<User> result = userMapper.selectPage(new Page<>(pageNo, pageSize), query);
        List<AdminUserVO> rows = new ArrayList<>();
        for (User user : result.getRecords()) rows.add(toVO(user));
        return PageDTO.of(result.getTotal(), result.getPages(), rows);
    }

    @Transactional(rollbackFor = Exception.class)
    public void create(AdminUserCreateFormDTO form) {
        if (!Integer.valueOf(UserRole.CONSUMER).equals(form.getRole())) {
            throw new ForbiddenException("只能创建普通用户，商家身份由店铺入驻审核授予");
        }
        ensureUniqueUsername(form.getUsername(), null);
        LocalDateTime now = LocalDateTime.now();
        User user = new User()
                .setUsername(form.getUsername().trim())
                .setPassword(passwordEncoder.encode(form.getPassword()))
                .setPhone(blankToNull(form.getPhone()))
                .setRole(UserRole.CONSUMER)
                .setStatus(UserStatus.NORMAL)
                .setBalance(0)
                .setCreateTime(now)
                .setUpdateTime(now);
        if (userMapper.insert(user) != 1) throw new BadRequestException("新增用户失败");
    }

    @Transactional(rollbackFor = Exception.class)
    public void update(Long id, AdminUserUpdateFormDTO form) {
        requireConsumerOrMerchant(form.getRole());
        User existing = requireUser(id);
        if (existing.getRole() == UserRole.PLATFORM_ADMIN) {
            throw new ForbiddenException("平台管理员账号不可通过用户管理修改");
        }
        if (!existing.getRole().equals(form.getRole())) {
            throw new ForbiddenException("用户角色不能在编辑资料时变更；角色变更需走独立授权流程");
        }
        ensureUniqueUsername(form.getUsername(), id);
        User update = new User().setId(id).setUsername(form.getUsername().trim())
                .setPhone(blankToNull(form.getPhone())).setUpdateTime(LocalDateTime.now());
        if (userMapper.updateById(update) != 1) throw new BadRequestException("更新用户失败");
    }

    @Transactional(rollbackFor = Exception.class)
    public void updateStatus(Long actorId, Long id, Integer status) {
        if (status == null || (status != UserStatus.FROZEN.getValue() && status != UserStatus.NORMAL.getValue())) {
            throw new BadRequestException("用户状态只能设置为冻结(0)或正常(1)");
        }
        if (actorId == null || actorId.equals(id)) throw new ForbiddenException("不能冻结或恢复当前管理员账号");
        User target = requireUser(id);
        if (target.getRole() == UserRole.PLATFORM_ADMIN) throw new ForbiddenException("不能从用户列表管理平台管理员账号");
        if (target.getRole() == UserRole.MERCHANT_ADMIN) throw new ForbiddenException("请通过店铺经营状态管理商家冻结与恢复");
        User update = new User().setId(id).setStatus(UserStatus.of(status)).setUpdateTime(LocalDateTime.now());
        if (userMapper.updateById(update) != 1) throw new BadRequestException("更新用户状态失败");
        String revokedKey = AuthTokenConstants.REVOKED_USER_PREFIX + id;
        if (status == UserStatus.FROZEN.getValue()) {
            long ttlSeconds = Math.max(60L, jwtProperties.getTokenTTL().getSeconds() + 60L);
            redisTemplate.opsForValue().set(revokedKey, "1", java.time.Duration.ofSeconds(ttlSeconds));
        } else {
            // Restoring the account also re-enables its still-valid sessions; the next token refresh
            // is governed by the normal JWT expiry.
            redisTemplate.delete(revokedKey);
        }
    }

    /**
     * Permanently erases a frozen consumer. Financial facts remain under anonymous ID 0.
     * Calls are idempotent across services so a retry can finish a partially completed saga.
     */
    @Transactional(rollbackFor = Exception.class)
    public void erase(Long actorId, Long id) {
        if (id == null || id <= ANONYMOUS_USER_ID) throw new ForbiddenException("匿名审计主体不可管理");
        if (actorId == null || actorId.equals(id)) throw new ForbiddenException("不能删除当前管理员账号");
        User target = userMapper.selectAdminTargetForUpdate(id);
        if (target == null) throw new BadRequestException("用户不存在");
        if (target.getStatus() != UserStatus.FROZEN) throw new BadRequestException("请先冻结用户，再执行永久删除");
        if (target.getRole() != UserRole.CONSUMER) throw new ForbiddenException("仅支持删除普通消费者账号，商家和平台管理员账号需单独处置");
        if (target.getBalance() != null && target.getBalance() != 0) {
            throw new BadRequestException("用户钱包余额必须为 0 才能删除；请先完成退款或结清");
        }
        assertCreditsSettled(id);

        // Preflight before revoking the account token or mutating remote records.
        tradeClient.checkUserOrderErasure(id);
        payClient.checkUserPaymentErasure(id);

        long revokeSeconds = Math.max(60L, jwtProperties.getTokenTTL().getSeconds() + 60L);
        redisTemplate.opsForValue().set(AuthTokenConstants.REVOKED_USER_PREFIX + id, "1",
                java.time.Duration.ofSeconds(revokeSeconds));

        // Each downstream operation is idempotent and fails closed when its service is unavailable.
        tradeClient.eraseUserOrderData(id);
        payClient.eraseUserPaymentData(id);
        cartClient.eraseUserCart(id);
        socialClient.eraseUserSocialData(id);
        itemClient.eraseUserAiData(id);
        Long previousActor = com.hmall.common.utils.UserContext.getUser();
        try {
            // The private AI service also owns long-term preference, episode, and behavior memories.
            // Its internal endpoint verifies the target identity supplied by the Feign interceptor.
            com.hmall.common.utils.UserContext.setUser(id);
            aiOutfitClient.eraseUserMemory(id, id);
        } catch (RuntimeException failure) {
            throw new CommonException("AI 记忆服务不可用，无法完成用户数据删除", failure, 503);
        } finally {
            if (previousActor == null) com.hmall.common.utils.UserContext.removeUser();
            else com.hmall.common.utils.UserContext.setUser(previousActor);
        }

        deleteWardrobeImages(id);
        jdbcTemplate.update("DELETE FROM address WHERE user_id = ?", id);
        jdbcTemplate.update("DELETE FROM user_body_profile WHERE user_id = ?", id);
        jdbcTemplate.update("DELETE FROM user_browse_history WHERE user_id = ?", id);
        jdbcTemplate.update("DELETE FROM user_favorite WHERE user_id = ?", id);
        jdbcTemplate.update("DELETE FROM user_preference WHERE user_id = ?", id);
        jdbcTemplate.update("DELETE FROM user_wardrobe WHERE user_id = ?", id);
        jdbcTemplate.update("DELETE FROM ai_credits_account WHERE user_id = ?", id);
        // Keep finance audit rows and remove their direct account attribution.
        jdbcTemplate.update("UPDATE ai_credits_recharge SET user_id = ? WHERE user_id = ?", ANONYMOUS_USER_ID, id);
        jdbcTemplate.update("UPDATE user_balance_ledger SET user_id = CASE WHEN user_id=? THEN ? ELSE user_id END, "
                        + "actor_user_id = CASE WHEN actor_user_id=? THEN ? ELSE actor_user_id END "
                        + "WHERE user_id=? OR actor_user_id=?",
                id, ANONYMOUS_USER_ID, id, ANONYMOUS_USER_ID, id, id);
        clearCreditRedisKeys(id);
        if (userMapper.deleteById(id) != 1) throw new BadRequestException("用户记录删除失败，清理操作可重试");
    }

    private void assertCreditsSettled(Long userId) {
        Integer dbPaid = jdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(paid_credits), 0) FROM ai_credits_account WHERE user_id = ?", Integer.class, userId);
        String redisPaid = redisTemplate.opsForValue().get("ai:credits:paid:" + userId);
        int paid;
        try {
            paid = redisPaid == null ? 0 : Integer.parseInt(redisPaid);
        } catch (NumberFormatException invalidBalance) {
            throw new BadRequestException("AI 充值积分余额异常，禁止删除");
        }
        if ((dbPaid != null && dbPaid > 0) || paid > 0) {
            throw new BadRequestException("用户仍有充值积分，必须先消费或按业务规则退款后再删除");
        }
        Set<String> frozen = redisTemplate.keys("ai:credits:frozen:" + userId + ":*");
        if (frozen != null && !frozen.isEmpty()) throw new BadRequestException("用户有进行中的 AI 任务，请完成后重试");
    }

    private void deleteWardrobeImages(Long userId) {
        List<String> paths = jdbcTemplate.query("SELECT item_type, photo_url, outfit_result_url, original_photo_url "
                        + "FROM user_wardrobe WHERE user_id = ?", (rs, row) -> {
                    int type = rs.getInt("item_type");
                    List<String> rowPaths = new ArrayList<>();
                    if (type == 2 || type == 3) rowPaths.add(rs.getString("photo_url"));
                    if (type == 4) rowPaths.add(rs.getString("outfit_result_url"));
                    rowPaths.add(rs.getString("original_photo_url"));
                    return rowPaths;
                }, userId).stream().flatMap(List::stream).filter(StringUtils::hasText)
                .filter(fileStorageStrategy::owns).distinct().collect(Collectors.toList());
        for (String path : paths) fileStorageStrategy.delete(path);
    }

    private void clearCreditRedisKeys(Long userId) {
        Set<String> keys = new LinkedHashSet<>();
        keys.add("ai:credits:free:" + userId);
        keys.add("ai:credits:paid:" + userId);
        keys.add("lock:credits:gift:" + userId);
        Set<String> frozen = redisTemplate.keys("ai:credits:frozen:" + userId + ":*");
        if (frozen != null) keys.addAll(frozen);
        Set<String> awardKeys = redisTemplate.keys("ai:credits:award:limit:" + userId + ":*");
        if (awardKeys != null) keys.addAll(awardKeys);
        redisTemplate.delete(keys);
    }

    private User requireUser(Long id) {
        if (id == null || id <= 0) throw new BadRequestException("用户 ID 无效");
        User user = userMapper.selectById(id);
        if (user == null) throw new BadRequestException("用户不存在");
        return user;
    }

    private void ensureUniqueUsername(String username, Long exceptId) {
        if (!StringUtils.hasText(username)) throw new BadRequestException("用户名不能为空");
        LambdaQueryWrapper<User> query = new LambdaQueryWrapper<User>().eq(User::getUsername, username.trim());
        if (exceptId != null) query.ne(User::getId, exceptId);
        if (userMapper.selectCount(query) > 0) throw new BadRequestException("用户名已存在");
    }

    private void requireConsumerOrMerchant(Integer role) {
        if (role == null || (role != UserRole.CONSUMER && role != UserRole.MERCHANT_ADMIN)) {
            throw new ForbiddenException("只能设置普通用户或商家管理员角色，不能通过此页面授予平台管理员权限");
        }
    }

    private String blankToNull(String value) { return StringUtils.hasText(value) ? value.trim() : null; }

    private AdminUserVO toVO(User user) {
        AdminUserVO vo = new AdminUserVO();
        vo.setId(user.getId());
        vo.setUsername(user.getUsername());
        vo.setPhone(user.getPhone());
        vo.setRole(user.getRole());
        vo.setStatus(user.getStatus() == null ? null : user.getStatus().getValue());
        vo.setCreateTime(user.getCreateTime());
        return vo;
    }
}
