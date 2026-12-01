package com.hmall.user.domain.vo;

import lombok.Data;

import java.time.LocalDateTime;

@Data
public class AdminUserVO {
    private Long id;
    private String username;
    private String phone;
    private Integer role;
    private Integer status;
    private LocalDateTime createTime;
}
