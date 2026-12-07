package com.hmall.cart.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.api.client.SkuClient;
import com.hmall.api.dto.SkuDTO;
import com.hmall.cart.domain.dto.CartFormDTO;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.exception.ForbiddenException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class OutfitCartAcceptanceService {
    private final JdbcTemplate jdbc;
    private final ICartService carts;
    private final SkuClient skus;
    private final ObjectMapper json;

    @Transactional
    public void accept(Long userId, Long recordId) {
        List<Map<String, Object>> records = jdbc.queryForList(
                "SELECT user_id,accepted,accepted_action,outfit_json FROM `hm-item`.ai_outfit_record WHERE id=? FOR SHARE",
                recordId);
        if (records.size() != 1 || !userId.equals(((Number) records.get(0).get("user_id")).longValue())) {
            throw new ForbiddenException("搭配记录不属于当前用户");
        }
        Map<String, Object> record = records.get(0);
        if (((Number) record.get("accepted")).intValue() != 1 || !"cart".equals(record.get("accepted_action"))) {
            throw new BadRequestException("请先采纳这套搭配并选择加购");
        }
        if (jdbc.update("INSERT IGNORE INTO cart_outfit_receipt(user_id,record_id) VALUES (?,?)", userId, recordId) == 0) {
            return;
        }
        JsonNode payload;
        try {
            payload = json.readTree(String.valueOf(record.get("outfit_json")));
        } catch (Exception invalid) {
            throw new BadRequestException("搭配商品资料无效");
        }
        if (payload == null || !payload.path("items").isArray()) {
            throw new BadRequestException("搭配商品资料无效");
        }
        Set<Long> added = new HashSet<>();
        for (JsonNode item : payload.path("items")) {
            if ("wardrobe".equals(item.path("source").asText()) || item.path("isWardrobePicked").asBoolean()) continue;
            long itemId = item.path("itemId").asLong(0);
            if (itemId <= 0 || !added.add(itemId)) continue;
            Long skuId = item.path("skuId").asLong(0);
            String size = payload.path("sizeMap").path(String.valueOf(itemId)).asText("");
            if (skuId <= 0) {
                SkuDTO chosen = size.isBlank() ? skus.queryDefaultSkuBySpuId(itemId) : sizeSku(itemId, size);
                if (chosen == null) throw new BadRequestException("请确认商品尺码后重试");
                skuId = chosen.getId();
            }
            SkuDTO current = skus.querySkuById(skuId);
            if (current == null || !Long.valueOf(itemId).equals(current.getSpuId()) ||
                    !Integer.valueOf(1).equals(current.getStatus()) || current.getStock() == null ||
                    current.getStock() <= 0) {
                throw new BadRequestException("搭配商品规格无库存或不可售");
            }
            CartFormDTO form = new CartFormDTO();
            form.setItemId(itemId);
            form.setSkuId(skuId);
            form.setBundleId("outfit-" + recordId);
            carts.addItem2Cart(form);
        }
        if (added.isEmpty()) throw new BadRequestException("搭配中没有需要购买的商品");
    }

    private SkuDTO sizeSku(long itemId, String size) {
        List<SkuDTO> candidates = skus.querySkusBySpuId(itemId);
        SkuDTO match = null;
        for (SkuDTO candidate : candidates) {
            try {
                JsonNode specs = json.readTree(candidate.getSpecJson());
                if (!Integer.valueOf(1).equals(candidate.getStatus()) || specs == null ||
                        !size.equals(specs.path("尺码").asText(specs.path("size").asText()))) continue;
                if (match != null) throw new BadRequestException("多个规格符合尺码，请明确选择颜色规格");
                match = candidate;
            } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                throw new BadRequestException("商品规格资料无效");
            }
        }
        return match;
    }
}
