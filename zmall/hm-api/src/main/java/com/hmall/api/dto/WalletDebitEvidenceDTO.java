package com.hmall.api.dto;

import lombok.Data;

/** Internal, read-only evidence used to reconcile a possibly lost wallet debit response. */
@Data
public class WalletDebitEvidenceDTO {
    private String outcome;
    private Long ledgerEntryId;
    private Long userId;
    private Long payOrderId;
    private Long amount;
    private Long delta;
    private Long refundedAmount;
    private Long beforeBalance;
    private Long afterBalance;
}
