package com.hmall.api.dto;

import lombok.Data;

/** Minimal internal evidence of a persisted review, scoped to the current buyer/order. */
@Data
public class ReviewReceiptDTO {
    private Long orderDetailId;
    private Long itemId;
    private boolean canFollowUp;
}
