package com.hmall.user.domain.po;

import lombok.Data;
import lombok.experimental.Accessors;

/** Immutable successful wallet mutation used for payment reconciliation. */
@Data
@Accessors(chain = true)
public class UserBalanceLedger {
    private Long id;
    private Long userId;
    private String businessKey;
    private String operationType;
    private Long payOrderId;
    private Long originalLedgerId;
    private Long amount;
    private Long delta;
    private Long beforeBalance;
    private Long afterBalance;
    private String requestHash;
    private Long actorUserId;
    private String correlationId;
}
