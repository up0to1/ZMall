package com.hmall.item.controller;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.api.dto.InventoryCommandDTO;
import com.hmall.api.dto.InventoryCommandLineDTO;
import com.hmall.api.dto.InventoryCommandResultDTO;
import com.hmall.common.domain.PageDTO;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.exception.CommonException;
import com.hmall.common.exception.UnauthorizedException;
import com.hmall.common.utils.UserContext;
import com.hmall.item.inventory.InventoryAuthorizationException;
import com.hmall.item.inventory.InventoryCommandService;
import com.hmall.item.inventory.InventoryConflictException;
import lombok.Data;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Merchant-owned SKU stock listing and optimistic, idempotent stock adjustment. */
@RestController
@RequestMapping("/items/admin/stock/skus")
public class MerchantSkuStockController {
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9:_./-]{1,80}");

    private final JdbcTemplate jdbc;
    private final InventoryCommandService commands;
    private final ObjectMapper json = new ObjectMapper()
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    public MerchantSkuStockController(JdbcTemplate jdbc, InventoryCommandService commands) {
        this.jdbc = jdbc;
        this.commands = commands;
    }

    @GetMapping
    public PageDTO<SkuStockRow> page(@RequestParam(value = "page", defaultValue = "1") int page,
                                    @RequestParam(value = "size", defaultValue = "10") int size,
                                    @RequestParam(value = "keyword", required = false) String keyword,
                                    @RequestParam(value = "lowStockThreshold", required = false) Integer lowStockThreshold) {
        long merchantId = actor();
        if (page < 1 || size < 1 || size > 200 || (lowStockThreshold != null && lowStockThreshold < 0)) {
            throw new BadRequestException("分页或库存阈值无效");
        }
        String search = keyword == null ? null : keyword.trim();
        String searchPattern = search == null || search.isEmpty() ? null : "%" + search + "%";
        String thresholdCondition = lowStockThreshold == null ? "" : " AND s.status = 1 AND s.stock <= ?";
        String filters = " FROM sku s JOIN item i ON i.id=s.spu_id "
                + "WHERE i.creater=? AND i.item_type=1 AND i.status IN (1,2) AND s.status IN (0,1)"
                + " AND (? IS NULL OR i.name LIKE ? OR s.name LIKE ? OR s.sku_code LIKE ?)" + thresholdCondition;
        Object[] filterArgs = lowStockThreshold == null
                ? new Object[]{merchantId, searchPattern, searchPattern, searchPattern, searchPattern}
                : new Object[]{merchantId, searchPattern, searchPattern, searchPattern, searchPattern, lowStockThreshold};
        Long total = jdbc.queryForObject("SELECT COUNT(*)" + filters, Long.class, filterArgs);
        long offset = (long) (page - 1) * size;
        List<SkuStockRow> rows = jdbc.query("SELECT i.id AS item_id, i.name AS product_name, i.status AS item_status, "
                        + "s.id AS sku_id, s.sku_code, s.name AS sku_name, s.price, s.stock, s.revision, s.spec_json, s.status AS sku_status"
                        + filters + " ORDER BY i.id DESC, s.sort ASC, s.id ASC LIMIT ? OFFSET ?",
                (rs, index) -> {
                    SkuStockRow row = new SkuStockRow();
                    row.setItemId(rs.getLong("item_id"));
                    row.setProductName(rs.getString("product_name"));
                    row.setItemStatus(rs.getInt("item_status"));
                    row.setSkuId(rs.getLong("sku_id"));
                    row.setSkuCode(rs.getString("sku_code"));
                    row.setSkuName(rs.getString("sku_name"));
                    row.setPrice(rs.getInt("price"));
                    row.setStock(rs.getInt("stock"));
                    row.setRevision(rs.getLong("revision"));
                    row.setSpecJson(rs.getString("spec_json"));
                    row.setSkuStatus(rs.getInt("sku_status"));
                    return row;
                }, append(filterArgs, size, offset));
        long count = total == null ? 0 : total;
        long pages = count == 0 ? 0 : (count + size - 1) / size;
        return PageDTO.of(count, pages, rows);
    }

    @PutMapping("/{skuId}")
    public InventoryCommandResultDTO adjust(@PathVariable Long skuId,
                                            @RequestHeader("Idempotency-Key") String clientKey,
                                            @RequestBody byte[] body) {
        long merchantId = actor();
        if (skuId == null || skuId <= 0 || clientKey == null || !IDEMPOTENCY_KEY.matcher(clientKey).matches()) {
            throw new BadRequestException("SKU 或幂等键无效");
        }
        StockAdjustmentRequest request = decode(body);
        if (request == null || request.getTargetStock() == null || request.getTargetStock() < 0
                || request.getExpectedRevision() == null || request.getExpectedRevision() < 0) {
            throw new BadRequestException("目标库存和当前 SKU 版本必填且不能为负数");
        }
        Long itemId = jdbc.query("SELECT i.id FROM sku s JOIN item i ON i.id=s.spu_id "
                        + "WHERE s.id=? AND i.creater=? AND i.item_type=1 AND i.status IN (1,2)",
                rs -> rs.next() ? rs.getLong(1) : null, skuId, merchantId);
        if (itemId == null) throw new CommonException("SKU 不存在或不属于当前商家", HttpStatus.NOT_FOUND.value());

        InventoryCommandDTO command = new InventoryCommandDTO();
        command.setOperationKey("MERCHANT_STOCK:" + merchantId + ":" + clientKey);
        command.setOperationType("ADJUST");
        command.setMerchantId(merchantId);
        command.setActorUserId(merchantId);
        command.setRequestOrigin("ZMALL_UI");
        command.setReasonCode("MERCHANT_STOCK_ADJUST");
        command.setReasonText("商家后台按 SKU 调整库存");
        command.setExpectedRevisions(Map.of(skuId.toString(), request.getExpectedRevision()));
        InventoryCommandLineDTO line = new InventoryCommandLineDTO();
        line.setOrderLineRef("sku:" + skuId);
        line.setItemId(itemId);
        line.setSkuId(skuId);
        line.setNum(request.getTargetStock());
        command.setLines(List.of(line));
        return commands.execute(command);
    }

    @ExceptionHandler(InventoryAuthorizationException.class)
    public ResponseEntity<Map<String, String>> forbidden(InventoryAuthorizationException error) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("code", "forbidden", "message", error.getMessage()));
    }

    @ExceptionHandler(InventoryConflictException.class)
    public ResponseEntity<Map<String, String>> conflict(InventoryConflictException error) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("code", "conflict", "message", error.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalid(IllegalArgumentException error) {
        return ResponseEntity.badRequest().body(Map.of("code", "validation", "message", error.getMessage()));
    }

    private long actor() {
        Long userId = UserContext.getUser();
        if (userId == null || userId <= 0) throw new UnauthorizedException("需要商家登录");
        return userId;
    }

    private StockAdjustmentRequest decode(byte[] body) {
        try {
            return json.readValue(body, StockAdjustmentRequest.class);
        } catch (IOException error) {
            throw new BadRequestException("无效库存调整正文", error);
        }
    }

    private Object[] append(Object[] base, Object... tail) {
        Object[] all = new Object[base.length + tail.length];
        System.arraycopy(base, 0, all, 0, base.length);
        System.arraycopy(tail, 0, all, base.length, tail.length);
        return all;
    }

    @Data
    public static class StockAdjustmentRequest {
        private Integer targetStock;
        private Long expectedRevision;
    }

    @Data
    public static class SkuStockRow {
        private Long itemId;
        private String productName;
        private Integer itemStatus;
        private Long skuId;
        private String skuCode;
        private String skuName;
        private Integer price;
        private Integer stock;
        private Long revision;
        private String specJson;
        private Integer skuStatus;
    }
}
