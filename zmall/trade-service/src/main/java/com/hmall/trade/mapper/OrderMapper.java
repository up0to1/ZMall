package com.hmall.trade.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hmall.trade.domain.po.Order;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * <p>
 *  Mapper 接口
 * </p>
 *
 * @author 虎哥
 * @since 2023-05-05
 */
public interface OrderMapper extends BaseMapper<Order> {

    @Select("SELECT o.user_id FROM order_detail d JOIN `order` o ON o.id = d.order_id "
            + "WHERE d.merchant_id = #{merchantId} AND o.order_type <> 2 "
            + "AND o.user_id > 0 AND o.status IN (2,3,4,6,7,8) "
            + "AND o.pay_time BETWEEN CURRENT_TIMESTAMP - INTERVAL 7 DAY AND CURRENT_TIMESTAMP "
            + "UNION "
            + "SELECT o.user_id FROM coupon c JOIN `order` o ON o.coupon_id = c.id "
            + "WHERE c.creater = #{merchantId} AND o.order_type = 2 "
            + "AND o.user_id > 0 AND o.status IN (2,3,4,6,7,8) "
            + "AND o.pay_time BETWEEN CURRENT_TIMESTAMP - INTERVAL 7 DAY AND CURRENT_TIMESTAMP")
    List<Long> recentPaidBuyers(@Param("merchantId") long merchantId);
}
