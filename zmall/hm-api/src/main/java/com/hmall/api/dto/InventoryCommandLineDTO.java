package com.hmall.api.dto;

import lombok.Data;

@Data
public class InventoryCommandLineDTO {
    private String orderLineRef;
    private Long itemId;
    private Long skuId;
    /** Quantity for DEDUCT/RESTORE/RECEIVE; target stock for ADJUST; target 0/1 flag for SET_STATUS (zero quantity delta). */
    private Integer num;
}
