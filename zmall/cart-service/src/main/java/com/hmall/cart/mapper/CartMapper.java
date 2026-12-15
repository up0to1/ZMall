package com.hmall.cart.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hmall.cart.domain.po.Cart;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/**
 * <p>
 * 订单详情表 Mapper 接口
 * </p>
 *
 * @author 虎哥
 * @since 2023-05-05
 */
public interface CartMapper extends BaseMapper<Cart> {

    /**
     * 按 itemId+userId 累加数量（兼容旧调用，skuId 为空时匹配 sku_id IS NULL 的记录）
     */
    @Update("UPDATE cart SET num = num + 1 WHERE user_id = #{userId} AND item_id = #{itemId} AND (sku_id <=> #{skuId})")
    int updateNum(@Param("itemId") Long itemId, @Param("skuId") Long skuId, @Param("userId") Long userId);

    @Update("UPDATE `hm-item`.shop_funnel f JOIN `hm-item`.item i "
                    + "ON i.id=f.item_id AND i.creater=f.merchant_id SET f.carted_at=NOW() "
                    + "WHERE i.id=#{itemId} AND f.buyer_key=UNHEX(SHA2(CONCAT(i.creater,':',#{buyer}),256)) "
                    + "AND f.view_day>=CURRENT_DATE - INTERVAL 29 DAY AND f.viewed_at<=NOW() AND f.carted_at IS NULL")
    int recordConversion(@Param("itemId") Long itemId, @Param("buyer") Long buyer);
}
