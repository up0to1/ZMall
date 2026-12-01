package com.hmall.trade.service;

import com.hmall.api.dto.OrderDetailDTO;
import com.hmall.api.dto.SkuDTO;
import com.hmall.api.dto.ItemDTO;
import com.hmall.api.client.SkuClient;
import com.hmall.common.exception.BadRequestException;
import com.hmall.trade.domain.po.OrderDetail;
import java.util.*;

/** Builds variant-specific server-priced snapshots without relying on the SPU default price. */
public final class SkuOrderAssembler {
    public List<OrderDetail> prepare(List<OrderDetailDTO> input, List<ItemDTO> items, SkuClient source) {
        if (input == null || input.isEmpty() || input.size() > 100 || items == null) {
            throw new BadRequestException("需要 1–100 条订单明细");
        }
        Map<Long, ItemDTO> products = new HashMap<>();
        for (ItemDTO item : items) products.put(item.getId(), item);
        List<OrderDetailDTO> resolved = new ArrayList<>();
        Map<Long, Long> defaults = new HashMap<>();
        for (OrderDetailDTO line : input) {
            if (line == null || line.getItemId() == null || line.getItemId() <= 0
                    || line.getNum() == null || line.getNum() <= 0) throw new BadRequestException("订单数量或商品无效");
            ItemDTO item = products.get(line.getItemId());
            if (item == null || !Integer.valueOf(1).equals(item.getStatus()) || !Integer.valueOf(1).equals(item.getItemType())) {
                throw new BadRequestException("商品不可售或需要秒杀通道");
            }
            Long skuId = line.getSkuId();
            if (skuId == null) {
                skuId = defaults.get(item.getId());
                if (skuId == null) {
                    List<SkuDTO> variants = source.querySkusBySpuId(item.getId());
                    if (variants == null) throw new BadRequestException("规格服务不可用");
                    List<SkuDTO> candidates = new ArrayList<>();
                    for (SkuDTO variant : variants) {
                        if (variant != null && item.getId().equals(variant.getSpuId())
                                && Integer.valueOf(1).equals(variant.getStatus()) && Integer.valueOf(1).equals(variant.getIsDefault())) {
                            candidates.add(variant);
                        }
                    }
                    if (candidates.size() != 1 || candidates.get(0).getId() == null) throw new BadRequestException("默认规格缺失或不唯一，请选择规格");
                    skuId = candidates.get(0).getId(); defaults.put(item.getId(), skuId);
                }
            }
            if (skuId <= 0) throw new BadRequestException("规格无效");
            resolved.add(new OrderDetailDTO().setItemId(item.getId()).setSkuId(skuId).setNum(line.getNum()));
        }
        Set<Long> ids = new LinkedHashSet<>();
        for (OrderDetailDTO line : resolved) ids.add(line.getSkuId());
        List<SkuDTO> found = source.querySkuByIds(ids);
        if (found == null) throw new BadRequestException("规格服务不可用");
        Map<Long, SkuDTO> skus = new HashMap<>();
        for (SkuDTO sku : found) {
            if (sku == null || skus.put(sku.getId(), sku) != null) throw new BadRequestException("规格响应无效");
        }
        List<OrderDetail> rows = assemble(resolved, skus);
        for (OrderDetail row : rows) {
            Long revision=skus.get(row.getSkuId()).getRevision();
            if(revision==null||revision<0) throw new BadRequestException("规格报价缺少有效版本，请重新获取");
            row.setSkuRevision(revision);
            ItemDTO item = products.get(row.getItemId());
            row.setName(item.getName() + (row.getName() == null ? "" : " / " + row.getName()));
            if (row.getImage() == null || row.getImage().isEmpty()) row.setImage(item.getImage());
            row.setCostPrice(item.getCostPrice() == null ? 0 : item.getCostPrice());
            row.setMerchantId(item.getCreater());
        }
        return rows;
    }
    public List<OrderDetail> assemble(List<OrderDetailDTO> input, Map<Long, SkuDTO> skus) {
        if (input == null || input.isEmpty() || input.size() > 100 || skus == null) {
            throw new BadRequestException("订单需要 1–100 条有效规格明细");
        }
        Map<Long, OrderDetail> result = new LinkedHashMap<>();
        try {
            for (OrderDetailDTO line : input) {
                if (line == null || line.getItemId() == null || line.getSkuId() == null
                        || line.getNum() == null || line.getNum() <= 0) {
                    throw new BadRequestException("订单需要商品、SKU 和正整数数量");
                }
                SkuDTO sku = skus.get(line.getSkuId());
                if (sku == null || !line.getSkuId().equals(sku.getId()) || !line.getItemId().equals(sku.getSpuId())) {
                    throw new BadRequestException("规格不存在或不属于指定商品");
                }
                if (!Integer.valueOf(1).equals(sku.getStatus()) || sku.getPrice() == null || sku.getPrice() < 0
                        || sku.getStock() == null || sku.getStock() < 0) {
                    throw new BadRequestException("规格不可售或价格库存无效");
                }
                OrderDetail row = result.get(sku.getId());
                if (row == null) {
                    row = new OrderDetail(); row.setItemId(sku.getSpuId()); row.setSkuId(sku.getId());
                    row.setName(sku.getName()); row.setImage(sku.getImage()); row.setPrice(sku.getPrice()); row.setNum(0);
                    result.put(sku.getId(), row);
                }
                row.setNum(Math.addExact(row.getNum(), line.getNum()));
                if (row.getNum() > sku.getStock()) throw new BadRequestException("规格库存不足");
            }
            List<OrderDetail> rows = new ArrayList<>(result.values());
            total(rows); // Reject monetary overflow before any order is persisted.
            return rows;
        } catch (ArithmeticException error) {
            throw new BadRequestException("订单数量或金额超过支持范围", error);
        }
    }

    public int total(List<OrderDetail> rows) {
        try {
            int total = 0;
            for (OrderDetail row : rows) total = Math.addExact(total, Math.multiplyExact(row.getPrice(), row.getNum()));
            return total;
        } catch (ArithmeticException error) {
            throw new BadRequestException("订单金额超过支持范围", error);
        }
    }

    public Map<Long, Integer> subtotalsByProduct(List<OrderDetail> rows) {
        Map<Long, Integer> result = new LinkedHashMap<>();
        try {
            for (OrderDetail row : rows) {
                result.merge(row.getItemId(), Math.multiplyExact(row.getPrice(), row.getNum()), Math::addExact);
            }
            return result;
        } catch (ArithmeticException error) {
            throw new BadRequestException("商品汇总金额超过支持范围", error);
        }
    }
}
