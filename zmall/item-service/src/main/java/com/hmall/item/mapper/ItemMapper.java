package com.hmall.item.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hmall.api.dto.OrderDetailDTO;
import com.hmall.item.domain.dto.MerchantCategoryCount;
import com.hmall.item.domain.po.Item;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * <p>
 * 商品表 Mapper 接口
 * </p>
 *
 * @author 虎哥
 * @since 2023-05-05
 */
public interface ItemMapper extends BaseMapper<Item> {
    @Select("SELECT grouped.categoryLabel AS name, COUNT(*) AS itemCount FROM ("
            + "SELECT COALESCE(NULLIF(CONCAT_WS(' / ', NULLIF(TRIM(root.name), ''), "
            + "NULLIF(TRIM(parent.name), ''), NULLIF(TRIM(c.name), '')), ''), "
            + "NULLIF(TRIM(i.category), ''), '未分类') AS categoryLabel "
            + "FROM item i LEFT JOIN category c ON c.id = i.category_id "
            + "LEFT JOIN category parent ON parent.id = c.parent_id "
            + "LEFT JOIN category root ON root.id = parent.parent_id "
            + "WHERE i.creater = #{merchantId} AND i.status IN (1, 2)) grouped "
            + "GROUP BY grouped.categoryLabel ORDER BY itemCount DESC, name ASC")
    List<MerchantCategoryCount> countMerchantItemsByCategory(@Param("merchantId") long merchantId);

    @Select("SELECT * FROM item WHERE id = #{id} FOR UPDATE")
    Item selectForInventoryUpdate(Long id);

    @Update("UPDATE item SET stock = stock - #{num} WHERE id = #{itemId} AND stock >= #{num}")
    int updateStock(OrderDetailDTO orderDetail);

    @Update("UPDATE item SET stock = stock + #{num} WHERE id = #{itemId}")
    int restoreStock(OrderDetailDTO orderDetail);
}
