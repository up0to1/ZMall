package com.hmall.api.dto;

import lombok.Data;

/** Buyer-facing order snapshot and review availability; never includes the buyer's identity. */
@Data
public class ReviewLineDTO {
    private Long id;
    private Long itemId;
    private Long skuId;
    private String name;
    private String image;
    private Integer num;
    private String state;
    private boolean canFollowUp;
}
