package com.hmall.api.dto;

import lombok.Data;
import java.util.Map;

@Data
public class InventoryCommandResultDTO {
    private Long operationId;
    private String status;
    private Map<String, Long> resourceRevisions;
    private String receiptRef;
    private String observedAt;
}
