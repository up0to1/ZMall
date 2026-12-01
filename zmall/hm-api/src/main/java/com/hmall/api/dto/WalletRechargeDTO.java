package com.hmall.api.dto;

import lombok.Data;

/** Explicit idempotency key for a local development-only simulated wallet top-up. */
@Data
public class WalletRechargeDTO {
    private Integer amount;
    private String rechargeKey;
}
