package com.hmall.api.dto;

import lombok.Data;

/** Trade-verified order snapshot, never accepted from the public review endpoint. */
@Data
public class VerifiedReviewDTO extends CommentCreateDTO {
    private Long merchantId;
    private String itemName;
}
