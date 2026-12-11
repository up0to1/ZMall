package com.hmall.item.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.exception.BizIllegalException;
import com.hmall.common.utils.BeanUtils;
import com.hmall.api.dto.ItemDTO;
import com.hmall.api.dto.OrderDetailDTO;
import com.hmall.api.client.TradeClient;
import com.hmall.item.domain.po.AttributeValue;
import com.hmall.item.domain.po.Item;
import com.hmall.item.domain.po.SpuAttrValue;
import com.hmall.item.mapper.AttributeValueMapper;
import com.hmall.item.mapper.ItemMapper;
import com.hmall.item.mapper.SpuAttrValueMapper;
import com.hmall.item.inventory.InventoryMutationPolicy;
import com.hmall.item.inventory.CatalogRevisionWriter;
import com.hmall.item.inventory.InventoryGuardedService;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.hmall.item.service.IItemService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.time.LocalDateTime;

@Slf4j
@Service
@RequiredArgsConstructor
public class ItemServiceImpl extends InventoryGuardedService<ItemMapper, Item> implements IItemService {

    private final SpuAttrValueMapper spuAttrValueMapper;
    private final AttributeValueMapper attributeValueMapper;
    private final TradeClient tradeClient;
    // v6 工具拓展：库存查询走 Redis 缓存（与 item-service 其他模块共享同一 Redis 实例）
    private final org.springframework.data.redis.core.StringRedisTemplate stringRedisTemplate;


    @Autowired(required = false)
    private CatalogRevisionWriter catalogRevisions;


    /** EAV 属性ID常量（与 hm-item.sql attribute 表定义对齐） */
    private static final Long ATTR_ID_COLOR = 1L;      // 颜色（销售属性，存文本值如 '白色'）
    private static final Long ATTR_ID_SIZE = 2L;        // 尺码（销售属性，存 JSON 数组文本如 '["M"]'）
    private static final Long ATTR_ID_MATERIAL = 3L;    // 材质（普通属性，存文本值如 '纯棉'）
    private static final Long ATTR_ID_SEASON = 4L;      // 季节（普通属性，存文本值如 'summer'）
    private static final Long ATTR_ID_STYLE = 5L;       // 风格（普通属性，存 JSON 数组文本如 '["休闲"]'）

    // Every successful mutation writes a durable projection invalidation in its transaction.
    // The relay reads only committed facts; the consumer reloads full current EAV/product state.

    @Override
    @Transactional
    public boolean save(Item item) {
        if (!Integer.valueOf(2).equals(item.getItemType())) {
            if (item.getCreater() == null || item.getCreater() <= 0) {
                throw new BadRequestException("新商品需要可信商家归属");
            }
            if (item.getStock() != null && item.getStock() != 0) {
                throw new BadRequestException("SKU_REQUIRED：新商品先以零库存创建，再通过规格库存入口入库");
            }
            if (item.getStatus() != null && item.getStatus() != 1 && item.getStatus() != 2) {
                throw new BadRequestException("无效新商品状态");
            }
            item.setStock(0);
        }
        boolean ok = super.save(item);
        if (ok) recordCatalogChange(item.getId(), true);
        return ok;
    }

    @Override
    @Transactional
    public boolean updateById(Item item) {
        Item oldItem = item.getId() == null ? null : currentForMutation(item.getId());
        if (oldItem == null) throw new BadRequestException("商品不存在");
        try {
            InventoryMutationPolicy.sanitizeProductUpdate(oldItem, item);
        } catch (IllegalArgumentException error) {
            throw new BadRequestException(error.getMessage(), error);
        }
        boolean ok = super.updateById(item);
        if (ok) recordCatalogChange(item.getId());
        return ok;
    }

    @Override
    @Transactional
    public boolean removeById(java.io.Serializable id) {
        // 1. 物理删除前先查商品名（用于订单快照前缀）
        Long itemId = (id instanceof Long) ? (Long) id : Long.valueOf(id.toString());
        Item existing = itemId != null ? currentForMutation(itemId) : null;
        if (existing != null && !Integer.valueOf(2).equals(existing.getItemType())) {
            // Preserve the original parent/SKU identity for pending cancellations and physical returns.
            if (Integer.valueOf(3).equals(existing.getStatus())) return true;
            return updateById(new Item().setId(itemId).setStatus(3));
        }
        String itemName = (existing != null) ? existing.getName() : null;

        // 2. 物理删除 item 记录
        boolean ok = super.removeById(id);
        if (ok && itemId != null) {
            // 3. 同步清理 EAV 属性（spu_attr_value）— 避免孤儿数据
            try {
                spuAttrValueMapper.delete(
                        new LambdaQueryWrapper<SpuAttrValue>().eq(SpuAttrValue::getSpuId, itemId));
            } catch (Exception e) {
                log.warn("清理 spu_attr_value 失败, itemId={}, error={}", itemId, e.getMessage());
            }
            // 4. 同步 Qdrant 向量库
            recordProjectionChange(itemId);
            // 5. 通知 trade-service 标记 order_detail 快照（事务提交后异步调，避免事务回滚后误调）
            if (existing != null) {
                final String finalItemName = itemName;
                registerAfterCommit(() -> {
                    try {
                        com.hmall.api.dto.ItemDeletedMessage msg =
                                new com.hmall.api.dto.ItemDeletedMessage(itemId, finalItemName);
                        tradeClient.markItemDeletedInOrders(msg);
                        log.info("已通知 trade-service 标记订单快照: itemId={}, itemName={}", itemId, finalItemName);
                    } catch (Exception e) {
                        log.error("通知 trade-service 标记订单快照失败, itemId={}", itemId, e);
                    }
                });
            }
        }
        return ok;
    }

    private Item currentForMutation(Long itemId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("库存模式的商品修改必须处于事务中");
        }
        return baseMapper.selectForInventoryUpdate(itemId);
    }

    private void recordCatalogChange(Long itemId) {
        recordCatalogChange(itemId,false);
    }

    private void recordCatalogChange(Long itemId,boolean creation) {
        Item latest = getById(itemId);
        if (latest == null) throw new IllegalStateException("商品资料变更后不可读");
        if (catalogRevisions == null) throw new IllegalStateException("商品版本记录组件未就绪");
        if (Integer.valueOf(2).equals(latest.getItemType())) {
            recordProjectionChange(itemId);
        } else {
            catalogRevisions.record(latest, creation);
        }
    }

    private void recordProjectionChange(Long itemId) {
        if (catalogRevisions == null) throw new IllegalStateException("商品版本记录组件未就绪");
        catalogRevisions.recordProjectionChange(itemId);
    }

    /**
     * 注册事务提交后回调；无事务时立即执行
     */
    private void registerAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    /**
     * 解析 spu_attr_value.value：
     * 若 value 是数字（attribute_value.id），从 attrValueMap 取实际值；
     * 否则直接返回 value 本身（文本属性直接存值）
     */
    private String resolveAttrValue(SpuAttrValue sav, Map<Long, String> attrValueMap) {
        String v = sav.getValue();
        if (v == null) {
            return null;
        }
        try {
            Long avId = Long.parseLong(v);
            String real = attrValueMap.get(avId);
            return real != null ? real : v;
        } catch (NumberFormatException e) {
            // 非数字，说明直接存的是文本值
            return v;
        }
    }

    @Override
    @Transactional
    public void deductStock(List<OrderDetailDTO> items) {
        verifyLegacyInventoryRoute(items);
        for (OrderDetailDTO item : items) {
            int rows = baseMapper.updateStock(item);
            if (rows == 0) {
                throw new BizIllegalException("库存不足！");
            }
            recordProjectionChange(item.getItemId());
        }
        // 失效库存缓存，保证 AI 随心搭读到最新库存
        invalidateStockCache(items.stream().map(OrderDetailDTO::getItemId).collect(Collectors.toList()));
    }

    @Override
    public List<ItemDTO> queryItemByIds(Collection<Long> ids) {
        List<Item> items = listByIds(ids);
        items = items.stream().filter(item -> !Integer.valueOf(3).equals(item.getStatus())).collect(Collectors.toList());
        return BeanUtils.copyList(items, ItemDTO.class);
    }

    @Override
    @Transactional
    public void restoreStock(List<OrderDetailDTO> items) {
        verifyLegacyInventoryRoute(items);
        for (OrderDetailDTO item : items) {
            // 商品已被删除则跳过，下架状态仍可恢复库存
            Item existItem = getById(item.getItemId());
            if (existItem == null) {
                log.warn("恢复库存跳过，商品已删除，itemId={}", item.getItemId());
                continue;
            }
            int rows = baseMapper.restoreStock(item);
            if (rows == 0) {
                log.warn("恢复库存未生效，itemId={}", item.getItemId());
            } else {
                recordProjectionChange(item.getItemId());
            }
        }
        // 失效库存缓存，保证 AI 随心搭读到最新库存
        invalidateStockCache(items.stream().map(OrderDetailDTO::getItemId).collect(Collectors.toList()));
    }

    @Override
    public Page<Item> queryMerchantPage(int page, int size, String keyword, Long merchantId) {
        LambdaQueryWrapper<Item> wrapper = new LambdaQueryWrapper<>();
        wrapper.ne(Item::getStatus, 3);
        if (merchantId != null) {
            wrapper.eq(Item::getCreater, merchantId);
        }
        if (keyword != null && !keyword.isEmpty()) {
            wrapper.like(Item::getName, keyword);
        }
        wrapper.orderByAsc(Item::getStock);
        return page(new Page<>(page, size), wrapper);
    }

    @Override
    public Page<Item> queryAdminPage(int page, int size, String name, Integer status, Integer itemType, Long merchantId) {
        LambdaQueryWrapper<Item> wrapper = new LambdaQueryWrapper<>();
        if (merchantId != null) {
            wrapper.eq(Item::getCreater, merchantId);
        }
        if (name != null && !name.isEmpty()) {
            wrapper.like(Item::getName, name);
        }
        if (status != null) {
            wrapper.eq(Item::getStatus, status);
        } else {
            // 默认不显示已删除的商品
            wrapper.ne(Item::getStatus, 3);
        }
        if (itemType != null) {
            wrapper.eq(Item::getItemType, itemType);
        }
        wrapper.orderByDesc(Item::getUpdateTime);
        return page(new Page<>(page, size), wrapper);
    }

    @Override
    public List<Item> getLowStockItems(int threshold, Long merchantId) {
        LambdaQueryWrapper<Item> wrapper = new LambdaQueryWrapper<Item>()
                .ne(Item::getStatus, 3)
                .le(Item::getStock, threshold);
        if (merchantId != null) {
            wrapper.eq(Item::getCreater, merchantId);
        }
        return list(wrapper.orderByAsc(Item::getStock));
    }

    @Override
    @Transactional
    public void adjustStock(Long itemId, int targetStock) {
        if (targetStock < 0) {
            throw new BadRequestException("库存不能为负数");
        }
        Item item = getById(itemId);
        if (item == null) {
            throw new BadRequestException("商品不存在");
        }
        if (!Integer.valueOf(2).equals(item.getItemType())) {
            throw new BadRequestException("SKU_REQUIRED：请通过规格库存入口调整，并提供版本及幂等键");
        }
        baseMapper.update(null, new LambdaUpdateWrapper<Item>()
                .eq(Item::getId, itemId)
                .set(Item::getStock, targetStock));
        log.info("库存调整: itemId={}, 原库存={}, 新库存={}", itemId, item.getStock(), targetStock);
        recordProjectionChange(itemId);
        // 失效库存缓存，保证 AI 随心搭读到最新库存
        invalidateStockCache(Collections.singletonList(itemId));
    }

    private void verifyLegacyInventoryRoute(List<OrderDetailDTO> lines) {
        if (lines == null || lines.isEmpty() || lines.stream().anyMatch(line -> line == null
                || line.getItemId() == null || line.getNum() == null || line.getNum() <= 0)) {
            throw new BadRequestException("无效库存明细");
        }
        Set<Long> itemIds = lines.stream().map(OrderDetailDTO::getItemId).collect(Collectors.toSet());
        List<Item> products = listByIds(itemIds);
        if (products.size() != itemIds.size()) throw new BadRequestException("商品不存在");
        try {
            InventoryMutationPolicy.requireLegacyRouteAllowed(products);
        } catch (IllegalArgumentException error) {
            throw new BadRequestException(error.getMessage(), error);
        }
    }

    @Override
    public long countByStatus(Integer status, Long merchantId) {
        return count(new LambdaQueryWrapper<Item>()
                .eq(Item::getStatus, status)
                .eq(merchantId != null, Item::getCreater, merchantId));
    }

    // ============================================================
    // EAV 属性读写（保证前后端数据一致性）
    // ============================================================
    // item 表已移除 color/season/style_tags/sizes/material 冗余字段，
    // 改用 spu_attr_value 表存储。以下方法封装 EAV 属性的 CRUD，
    // 使 Controller 层可像操作普通字段一样读写这些属性。

    /** 全部 EAV 属性ID列表（用于批量查询/删除） */
    private static final List<Long> ALL_EAV_ATTR_IDS = Collections.unmodifiableList(
            Arrays.asList(ATTR_ID_COLOR, ATTR_ID_SIZE, ATTR_ID_MATERIAL, ATTR_ID_SEASON, ATTR_ID_STYLE)
    );

    @Override
    @Transactional
    public void saveItemWithEav(Item item, ItemDTO dto) {
        // 1. 写 item 表（内部已处理 Qdrant 同步注册）
        save(item);
        // 2. 写 EAV 属性表
        saveSpuAttrValues(item.getId(), dto);
    }

    @Override
    @Transactional
    public void updateItemWithEav(Item item, ItemDTO dto) {
        // 商品和 EAV 与失效事件一起提交，消费者读取完整快照。
        updateById(item);
        // 2. 更新 EAV 属性表（先删后插）
        upsertSpuAttrValues(item.getId(), dto);
    }

    /**
     * 保存 SPU 属性值到 spu_attr_value 表（新增商品时调用）
     */
    private void saveSpuAttrValues(Long spuId, ItemDTO dto) {
        if (spuId == null || dto == null) return;
        for (SpuAttrValue attr : buildSpuAttrValues(spuId, dto)) {
            spuAttrValueMapper.insert(attr);
        }
    }

    /**
     * 更新 SPU 属性值（先删后插，编辑商品时调用）
     */
    private void upsertSpuAttrValues(Long spuId, ItemDTO dto) {
        if (spuId == null || dto == null) return;
        // 先删除该 SPU 的所有 EAV 属性值
        spuAttrValueMapper.delete(new LambdaQueryWrapper<SpuAttrValue>()
                .eq(SpuAttrValue::getSpuId, spuId)
                .in(SpuAttrValue::getAttributeId, ALL_EAV_ATTR_IDS));
        // 再插入新值
        for (SpuAttrValue attr : buildSpuAttrValues(spuId, dto)) {
            spuAttrValueMapper.insert(attr);
        }
    }

    /**
     * 从 DTO 构建 SpuAttrValue 列表（仅非空字段）
     * <p>color/season/material 存文本值；styleTags/sizes 存 JSON 数组文本（前端已 stringify）
     */
    private List<SpuAttrValue> buildSpuAttrValues(Long spuId, ItemDTO dto) {
        List<SpuAttrValue> attrs = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now();
        if (isNotEmpty(dto.getColor())) {
            attrs.add(newSpuAttr(spuId, ATTR_ID_COLOR, dto.getColor(), now));
        }
        if (isNotEmpty(dto.getSizes())) {
            attrs.add(newSpuAttr(spuId, ATTR_ID_SIZE, dto.getSizes(), now));
        }
        if (isNotEmpty(dto.getMaterial())) {
            attrs.add(newSpuAttr(spuId, ATTR_ID_MATERIAL, dto.getMaterial(), now));
        }
        if (isNotEmpty(dto.getSeason())) {
            attrs.add(newSpuAttr(spuId, ATTR_ID_SEASON, dto.getSeason(), now));
        }
        if (isNotEmpty(dto.getStyleTags())) {
            attrs.add(newSpuAttr(spuId, ATTR_ID_STYLE, dto.getStyleTags(), now));
        }
        return attrs;
    }

    private SpuAttrValue newSpuAttr(Long spuId, Long attrId, String value, LocalDateTime now) {
        SpuAttrValue sav = new SpuAttrValue();
        sav.setSpuId(spuId);
        sav.setAttributeId(attrId);
        sav.setValue(value);
        sav.setCreateTime(now);
        return sav;
    }

    private static boolean isNotEmpty(String s) {
        return s != null && !s.isEmpty();
    }

    @Override
    public void fillEavAttrs(ItemDTO dto) {
        if (dto == null || dto.getId() == null) return;
        // 查询该 SPU 的所有 EAV 属性
        List<SpuAttrValue> attrs = spuAttrValueMapper.selectList(
                new LambdaQueryWrapper<SpuAttrValue>()
                        .eq(SpuAttrValue::getSpuId, dto.getId())
                        .in(SpuAttrValue::getAttributeId, ALL_EAV_ATTR_IDS));
        Map<Long, SpuAttrValue> attrMap = new HashMap<>();
        for (SpuAttrValue sav : attrs) {
            attrMap.put(sav.getAttributeId(), sav);
        }
        populateDtoFromEav(dto, attrMap);
    }

    @Override
    public void fillEavAttrsBatch(List<ItemDTO> dtos) {
        if (dtos == null || dtos.isEmpty()) return;
        // 收集 spuId
        List<Long> spuIds = new ArrayList<>();
        for (ItemDTO dto : dtos) {
            if (dto.getId() != null) spuIds.add(dto.getId());
        }
        if (spuIds.isEmpty()) return;

        // 批量查询所有 EAV 属性（避免 N+1）
        List<SpuAttrValue> allAttrs = spuAttrValueMapper.selectList(
                new LambdaQueryWrapper<SpuAttrValue>()
                        .in(SpuAttrValue::getSpuId, spuIds)
                        .in(SpuAttrValue::getAttributeId, ALL_EAV_ATTR_IDS));

        // 按 spuId 分组
        Map<Long, Map<Long, SpuAttrValue>> spuAttrMap = new HashMap<>();
        for (SpuAttrValue sav : allAttrs) {
            spuAttrMap.computeIfAbsent(sav.getSpuId(), k -> new HashMap<>())
                    .put(sav.getAttributeId(), sav);
        }

        // 填充每个 DTO
        for (ItemDTO dto : dtos) {
            if (dto.getId() == null) continue;
            Map<Long, SpuAttrValue> attrMap = spuAttrMap.get(dto.getId());
            if (attrMap != null) {
                populateDtoFromEav(dto, attrMap);
            }
        }
    }

    /**
     * 从 EAV 属性 map 填充 DTO
     * <p>color/season 存文本值，resolveAttrValue 直接返回；兼容旧的 attribute_value.id 存储
     */
    private void populateDtoFromEav(ItemDTO dto, Map<Long, SpuAttrValue> attrMap) {
        if (attrMap == null || attrMap.isEmpty()) return;

        // 收集需要二次查询的 attribute_value.id（颜色/季节）
        List<Long> attrValueIds = new ArrayList<>();
        SpuAttrValue colorSav = attrMap.get(ATTR_ID_COLOR);
        SpuAttrValue seasonSav = attrMap.get(ATTR_ID_SEASON);
        if (colorSav != null) collectAttrValueId(colorSav, attrValueIds);
        if (seasonSav != null) collectAttrValueId(seasonSav, attrValueIds);

        // 批量查询 attribute_value 取实际值
        Map<Long, String> attrValueMap = new HashMap<>();
        if (!attrValueIds.isEmpty()) {
            List<AttributeValue> values = attributeValueMapper.selectBatchIds(attrValueIds);
            for (AttributeValue av : values) {
                attrValueMap.put(av.getId(), av.getValue());
            }
        }

        // 填充 DTO（color/season 走 resolveAttrValue 兼容 id/文本两种存储）
        if (colorSav != null) dto.setColor(resolveAttrValue(colorSav, attrValueMap));
        if (seasonSav != null) dto.setSeason(resolveAttrValue(seasonSav, attrValueMap));

        // styleTags/sizes/material 直接取文本值
        SpuAttrValue styleSav = attrMap.get(ATTR_ID_STYLE);
        if (styleSav != null) dto.setStyleTags(styleSav.getValue());

        SpuAttrValue sizeSav = attrMap.get(ATTR_ID_SIZE);
        if (sizeSav != null) dto.setSizes(sizeSav.getValue());

        SpuAttrValue materialSav = attrMap.get(ATTR_ID_MATERIAL);
        if (materialSav != null) dto.setMaterial(materialSav.getValue());
    }

    /**
     * 收集 spu_attr_value.value 中的 attribute_value.id（仅数字值）
     */
    private void collectAttrValueId(SpuAttrValue sav, List<Long> ids) {
        if (sav.getValue() == null) return;
        try {
            ids.add(Long.parseLong(sav.getValue()));
        } catch (NumberFormatException ignore) {
            // 非数字（直接存的文本值），跳过
        }
    }

    // ===== v6 工具拓展：库存批量查询 + 销量趋势查询（供 Python ai-outfit 调用）=====

    /** Redis 库存缓存 key 前缀（与 item-service 自身缓存对齐） */
    private static final String STOCK_CACHE_KEY_PREFIX = "item:stock:";
    /** 库存缓存 TTL：5 分钟（秒） */
    private static final long STOCK_CACHE_TTL_SECONDS = 300;

    @Override
    public Map<Long, Integer> batchQueryInventory(List<Long> itemIds) {
        if (itemIds == null || itemIds.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Long, Integer> result = new HashMap<>();
        // 1. 先批量查 Redis 缓存
        List<String> keys = new ArrayList<>(itemIds.size());
        for (Long id : itemIds) {
            keys.add(STOCK_CACHE_KEY_PREFIX + id);
        }
        List<String> cachedValues = stringRedisTemplate.opsForValue().multiGet(keys);
        List<Long> missedIds = new ArrayList<>();
        for (int i = 0; i < itemIds.size(); i++) {
            String val = cachedValues.get(i);
            if (val != null) {
                try {
                    result.put(itemIds.get(i), Integer.parseInt(val));
                } catch (NumberFormatException ignore) {
                    missedIds.add(itemIds.get(i));
                }
            } else {
                missedIds.add(itemIds.get(i));
            }
        }
        // 2. 缓存未命中的查数据库
        if (!missedIds.isEmpty()) {
            List<Item> items = listByIds(missedIds);
            Map<Long, Integer> dbStockMap = new HashMap<>();
            for (Item item : items) {
                int stock = item.getStock() != null ? item.getStock() : 0;
                dbStockMap.put(item.getId(), stock);
                result.put(item.getId(), stock);
            }
            // 商品不存在的填 0
            for (Long id : missedIds) {
                if (!dbStockMap.containsKey(id)) {
                    result.put(id, 0);
                }
            }
            // 3. 回填 Redis 缓存（pipeline 减少网络往返）
            org.springframework.data.redis.core.RedisCallback<Object> pipelineAction = connection -> {
                org.springframework.data.redis.connection.StringRedisConnection conn =
                        (org.springframework.data.redis.connection.StringRedisConnection) connection;
                for (Map.Entry<Long, Integer> e : dbStockMap.entrySet()) {
                    conn.setEx(STOCK_CACHE_KEY_PREFIX + e.getKey(),
                            STOCK_CACHE_TTL_SECONDS, String.valueOf(e.getValue()));
                }
                // 不存在的商品也缓存 0（防穿透，TTL 缩短到 60s）
                for (Long id : missedIds) {
                    if (!dbStockMap.containsKey(id)) {
                        conn.setEx(STOCK_CACHE_KEY_PREFIX + id, 60, "0");
                    }
                }
                return null;
            };
            try {
                stringRedisTemplate.executePipelined(pipelineAction);
            } catch (Exception e) {
                log.warn("库存缓存回填失败（不影响主流程）: {}", e.getMessage());
            }
        }
        return result;
    }

    /**
     * 失效库存缓存（在库存变更时调用，保证 AI 随心搭读到最新库存）
     * key 格式：item:stock:{itemId}
     */
    private void invalidateStockCache(Collection<Long> itemIds) {
        if (itemIds == null || itemIds.isEmpty()) return;
        try {
            List<String> keys = new ArrayList<>(itemIds.size());
            for (Long id : itemIds) {
                keys.add(STOCK_CACHE_KEY_PREFIX + id);
            }
            stringRedisTemplate.delete(keys);
        } catch (Exception e) {
            log.warn("失效库存缓存失败（不影响主流程）: {}", e.getMessage());
        }
    }

    @Override
    public List<ItemDTO> getTrendingItems(String category, int days, int topK) {
        if (topK <= 0) topK = 50;
        if (days <= 0) days = 30;
        // 基于商品累计销量（item.sold 字段）排序，反映长期热销趋势
        // 注：days 参数保留为向后兼容，当前实现不按时间窗口过滤（避免 join order 表的复杂度）
        //     如需精确的"近 N 天"销量，需联查 order_detail 表按 create_time 聚合
        LambdaQueryWrapper<Item> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(Item::getStatus, 1);  // 仅上架商品
        if (category != null && !category.isEmpty()) {
            wrapper.eq(Item::getCategory, category);
        }
        wrapper.orderByDesc(Item::getSold);
        wrapper.last("LIMIT " + topK);
        List<Item> items = list(wrapper);
        return BeanUtils.copyList(items, ItemDTO.class);
    }
}
