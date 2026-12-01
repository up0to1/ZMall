package com.hmall.api.dto;

import lombok.Data;

/** Trusted internal wallet refund command; callers must preserve refundKey across retries. */
@Data
public class WalletRefundDTO {
    private Long userId;
    private Long payOrderId;
    private Integer amount;
    private String refundKey;
    private Long actorUserId;
}
