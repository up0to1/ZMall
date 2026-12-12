package com.hmall.item.controller;


import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.OrderItem;
import com.baomidou.mybatisplus.core.toolkit.support.SFunction;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hmall.common.domain.PageDTO;
import com.hmall.common.utils.BeanUtils;
import com.hmall.api.dto.ItemDTO;
import com.hmall.item.domain.po.Item;
import com.hmall.item.domain.query.ItemPageQuery;
import com.hmall.item.service.IItemService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.RequiredArgsConstructor;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Api(tags = "搜索相关接口")
@RestController
@RequestMapping("/search")
@RequiredArgsConstructor
public class SearchController {

    private static final Set<String> SORT_COLUMNS = Set.of("price", "sold", "id", "create_time", "update_time");
    private final IItemService itemService;
    private final JdbcTemplate jdbc;
    private static final String SKU_COLOR =
            "COALESCE(JSON_UNQUOTE(JSON_EXTRACT(s.spec_json, '$.\"颜色\"')), JSON_UNQUOTE(JSON_EXTRACT(s.spec_json, '$.color')))";
    private static final String SKU_SIZE =
            "COALESCE(JSON_UNQUOTE(JSON_EXTRACT(s.spec_json, '$.\"尺码\"')), JSON_UNQUOTE(JSON_EXTRACT(s.spec_json, '$.size')))";

    @ApiOperation("搜索商品")
    @GetMapping("/list")
    public PageDTO<ItemDTO> search(ItemPageQuery query) {
        // 分页查询
        Page<Item> page = new Page<>(query.getPageNo(), query.getPageSize());
        // 排序（使用 OrderItem 替代废弃的 setAsc/setDesc）
        if (query.getSortBy() != null && SORT_COLUMNS.contains(query.getSortBy())) {
            if (Boolean.TRUE.equals(query.getIsAsc())) {
                page.addOrder(OrderItem.asc(query.getSortBy()));
            } else {
                page.addOrder(OrderItem.desc(query.getSortBy()));
            }
        }
        page.addOrder(OrderItem.asc("id"));
        Page<Item> result = itemService.page(page, matching(query, true, true));
        // 封装并返回
        return PageDTO.of(result.getTotal(), result.getPages(), BeanUtils.copyList(result.getRecords(), ItemDTO.class));
    }

    @ApiOperation("查询在售商品的分类与品牌筛选项")
    @PostMapping("/filters")
    public Map<String, List<String>> filters(@RequestBody ItemPageQuery query) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        result.put("category", options(matching(query, false, true), Item::getCategory));
        result.put("brand", options(matching(query, true, false), Item::getBrand));
        result.put("color", facet(SKU_COLOR, 1));
        result.put("skuSize", facet(SKU_SIZE, 2));
        result.put("style", facet(null, 5));
        return result;
    }

    private List<String> options(LambdaQueryWrapper<Item> wrapper, SFunction<Item, String> field) {
        wrapper.select(field).isNotNull(field).ne(field, "").groupBy(field).orderByAsc(field);
        return itemService.list(wrapper).stream().map(field).collect(Collectors.toList());
    }

    private LambdaQueryWrapper<Item> matching(ItemPageQuery query, boolean category, boolean brand) {
        LambdaQueryWrapper<Item> conditions = new LambdaQueryWrapper<Item>()
                .eq(Item::getStatus, 1)
                .like(StrUtil.isNotBlank(query.getKey()), Item::getName, query.getKey())
                .eq(category && StrUtil.isNotBlank(query.getCategory()), Item::getCategory, query.getCategory())
                .eq(brand && StrUtil.isNotBlank(query.getBrand()), Item::getBrand, query.getBrand())
                .eq(query.getCreater() != null, Item::getCreater, query.getCreater())
                .ge(query.getMinPrice() != null, Item::getPrice, query.getMinPrice())
                .le(query.getMaxPrice() != null, Item::getPrice, query.getMaxPrice());
        boolean color = StrUtil.isNotBlank(query.getColor());
        boolean size = StrUtil.isNotBlank(query.getSkuSize());
        boolean stock = Boolean.TRUE.equals(query.getInStock());
        if (color || size || stock) {
            java.util.ArrayList<Object> args = new java.util.ArrayList<>();
            String sku = "EXISTS (SELECT 1 FROM sku s WHERE s.spu_id=item.id AND s.status=1"
                    + (stock ? " AND s.stock>0" : "");
            if (color) {
                sku += " AND " + catalogText(SKU_COLOR) + "={" + args.size() + "}";
                args.add(query.getColor());
            }
            if (size) {
                sku += " AND " + catalogText(SKU_SIZE) + "={" + args.size() + "}";
                args.add(query.getSkuSize());
            }
            String fallback = "NOT EXISTS (SELECT 1 FROM sku s WHERE s.spu_id=item.id AND s.status=1)"
                    + (stock ? " AND item.stock>0" : "");
            if (color) {
                fallback += " AND " + hasAttribute(1, args.size());
                args.add(query.getColor());
            }
            if (size) {
                fallback += " AND " + hasAttribute(2, args.size());
                args.add(query.getSkuSize());
            }
            conditions.apply("(" + sku + ") OR (" + fallback + "))", args.toArray());
        }
        if (StrUtil.isNotBlank(query.getStyle())) {
            conditions.apply(hasAttribute(5, 0), query.getStyle());
        }
        return conditions;
    }

    private static final String ATTR_VALUES =
            "CASE WHEN JSON_VALID(a.value) AND LEFT(TRIM(a.value),1)='[' THEN a.value ELSE JSON_ARRAY(a.value) END";

    private String hasAttribute(int attribute, int bind) {
        return "EXISTS (SELECT 1 FROM spu_attr_value a CROSS JOIN JSON_TABLE(" + ATTR_VALUES
                + ", '$[*]' COLUMNS(v VARCHAR(256) PATH '$')) vals"
                + " LEFT JOIN attribute_value av ON av.attribute_id=a.attribute_id AND CAST(av.id AS CHAR)=vals.v"
                + " WHERE a.spu_id=item.id AND a.attribute_id=" + attribute
                + " AND " + catalogText("COALESCE(av.value,vals.v)") + "={" + bind + "})";
    }

    private List<String> facet(String skuExpression, int attribute) {
        String values = "SELECT " + catalogText("COALESCE(av.value,vals.v)") + " AS label FROM spu_attr_value a "
                + "JOIN item i ON i.id=a.spu_id AND i.status=1 "
                + "CROSS JOIN JSON_TABLE(" + ATTR_VALUES + ", '$[*]' COLUMNS(v VARCHAR(256) PATH '$')) vals "
                + "LEFT JOIN attribute_value av ON av.attribute_id=a.attribute_id AND CAST(av.id AS CHAR)=vals.v "
                + "WHERE a.attribute_id=" + attribute;
        if (skuExpression != null) {
            values += " UNION SELECT " + catalogText(skuExpression)
                    + " FROM sku s JOIN item i ON i.id=s.spu_id AND i.status=1 WHERE s.status=1";
        }
        return jdbc.queryForList("SELECT DISTINCT label FROM (" + values
                + ") choices WHERE label IS NOT NULL AND label<>'' ORDER BY label LIMIT 80", String.class);
    }

    private static String catalogText(String expression) {
        return "CONVERT(" + expression + " USING utf8mb4) COLLATE utf8mb4_general_ci";
    }
}
