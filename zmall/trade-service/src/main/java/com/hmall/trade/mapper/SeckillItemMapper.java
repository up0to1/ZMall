package com.hmall.trade.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hmall.trade.domain.po.SeckillItem;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface SeckillItemMapper extends BaseMapper<SeckillItem> {
    @Select("SELECT COALESCE(SUM(d.num), 0) FROM order_detail d JOIN `order` o ON o.id = d.order_id "
            + "WHERE d.merchant_id = #{merchantId} AND d.item_id = #{itemId} "
            + "AND o.order_type = 3 AND o.status IN (2,3,4,6,7,8) "
            + "AND o.create_time >= FROM_UNIXTIME(#{startsAt}) AND o.create_time < FROM_UNIXTIME(#{endsAt})")
    long countPaidActivityUnits(@Param("merchantId") long merchantId, @Param("itemId") long itemId,
                                @Param("startsAt") long startsAt, @Param("endsAt") long endsAt);
}
