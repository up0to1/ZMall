package com.hmall.user.controller;

import com.hmall.common.domain.PageDTO;
import com.hmall.common.enums.UserRole;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.user.domain.dto.AdminUserCreateFormDTO;
import com.hmall.user.domain.dto.AdminUserUpdateFormDTO;
import com.hmall.user.domain.vo.AdminUserVO;
import com.hmall.user.service.AdminUserService;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/users/admin")
@RequiredArgsConstructor
public class AdminUserController {
    private final AdminUserService adminUserService;

    @GetMapping("/page")
    public PageDTO<AdminUserVO> page(@RequestHeader(value = "user-role", required = false) Integer role,
                                     @RequestParam(value = "pageNo", defaultValue = "1") int pageNo,
                                     @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
                                     @RequestParam(value = "keyword", required = false) String keyword,
                                     @RequestParam(value = "role", required = false) Integer targetRole,
                                     @RequestParam(value = "status", required = false) Integer status) {
        requirePlatformAdmin(role);
        return adminUserService.page(pageNo, pageSize, keyword, targetRole, status);
    }

    @PostMapping
    public void create(@RequestHeader(value = "user-role", required = false) Integer role,
                       @RequestBody @Validated AdminUserCreateFormDTO form) {
        requirePlatformAdmin(role);
        adminUserService.create(form);
    }

    @PutMapping("/{id}")
    public void update(@RequestHeader(value = "user-role", required = false) Integer role,
                       @PathVariable Long id, @RequestBody @Validated AdminUserUpdateFormDTO form) {
        requirePlatformAdmin(role);
        adminUserService.update(id, form);
    }

    @PutMapping("/{id}/status")
    public void updateStatus(@RequestHeader(value = "user-role", required = false) Integer role,
                             @RequestHeader(value = "user-info", required = false) Long actorId,
                             @PathVariable Long id, @RequestParam Integer status) {
        requirePlatformAdmin(role);
        adminUserService.updateStatus(actorId, id, status);
    }

    @DeleteMapping("/{id}")
    public void erase(@RequestHeader(value = "user-role", required = false) Integer role,
                      @RequestHeader(value = "user-info", required = false) Long actorId,
                      @PathVariable Long id) {
        requirePlatformAdmin(role);
        adminUserService.erase(actorId, id);
    }

    private void requirePlatformAdmin(Integer role) {
        if (role == null || role != UserRole.PLATFORM_ADMIN) throw new ForbiddenException("需要平台管理员权限");
    }
}
