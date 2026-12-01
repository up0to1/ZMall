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
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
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
        return Map.of(
                "category", options(matching(query, false, true), Item::getCategory),
                "brand", options(matching(query, true, false), Item::getBrand));
    }

    private List<String> options(LambdaQueryWrapper<Item> wrapper, SFunction<Item, String> field) {
        wrapper.select(field).isNotNull(field).ne(field, "").groupBy(field).orderByAsc(field);
        return itemService.list(wrapper).stream().map(field).collect(Collectors.toList());
    }

    private LambdaQueryWrapper<Item> matching(ItemPageQuery query, boolean category, boolean brand) {
        return new LambdaQueryWrapper<Item>()
                .eq(Item::getStatus, 1)
                .like(StrUtil.isNotBlank(query.getKey()), Item::getName, query.getKey())
                .eq(category && StrUtil.isNotBlank(query.getCategory()), Item::getCategory, query.getCategory())
                .eq(brand && StrUtil.isNotBlank(query.getBrand()), Item::getBrand, query.getBrand())
                .eq(query.getCreater() != null, Item::getCreater, query.getCreater())
                .ge(query.getMinPrice() != null, Item::getPrice, query.getMinPrice())
                .le(query.getMaxPrice() != null, Item::getPrice, query.getMaxPrice());
    }
}
