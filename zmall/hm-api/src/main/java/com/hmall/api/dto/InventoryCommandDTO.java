package com.hmall.api.dto;

import lombok.Data;
import java.util.List;
import java.util.Map;

@Data
public class InventoryCommandDTO {
    private String operationKey;
    /** DEDUCT/RESTORE are trade-only; RECEIVE/ADJUST/SET_STATUS require a trusted merchant. */
    private String operationType;
    private String originalOperationKey;
    private Long merchantId;
    /** Set only by the authenticated Mall Work connector boundary. */
    private Long actorUserId;
    private String requestOrigin;
    private String originClientId;
    private String confirmationId;
    private String confirmationHash;
    private String reasonCode;
    private String reasonText;
    private Map<String, Long> expectedRevisions;
    private List<InventoryCommandLineDTO> lines;
}
