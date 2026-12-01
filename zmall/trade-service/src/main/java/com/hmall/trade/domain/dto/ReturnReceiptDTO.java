package com.hmall.trade.domain.dto;

import lombok.Data;
import java.util.List;

@Data
public class ReturnReceiptDTO {
    private List<Line> lines;
    @Data public static class Line {
        private Long orderDetailId;
        private Integer quantity;
    }
    @Data public static class Result {
        private String receiptId;
        private String operationKey;
        private String status;
    }
}
