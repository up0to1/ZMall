package com.hmall.user.domain.dto;

import lombok.Data;

import javax.validation.constraints.NotBlank;
import javax.validation.constraints.NotNull;
import javax.validation.constraints.Size;

@Data
public class AdminUserUpdateFormDTO {
    @NotBlank
    @Size(max = 50)
    private String username;

    @Size(max = 20)
    private String phone;

    @NotNull
    private Integer role;
}
