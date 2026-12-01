package com.hmall.user.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;

import com.hmall.user.domain.po.User;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * <p>
 * 用户表 Mapper 接口
 * </p>
 *
 * @author 虎哥
 * @since 2023-05-05
 */
public interface UserMapper extends BaseMapper<User> {
    @Select("SELECT * FROM user WHERE id=#{userId} FOR UPDATE")
    User selectAdminTargetForUpdate(@Param("userId") Long userId);

    @Select("SELECT id,password,balance FROM user WHERE id=#{userId} FOR UPDATE")
    User selectByIdForUpdate(@Param("userId") Long userId);

    @Update("update user set balance = balance - #{totalFee} where id = #{userId} and balance >= #{totalFee}")
    int updateMoney(@Param("userId") Long userId, @Param("totalFee") Integer totalFee);

    @Update("UPDATE user SET balance=balance+#{amount} WHERE id=#{userId} "
            + "AND balance>=0 AND balance<=2147483647-#{amount}")
    int increaseMoney(@Param("userId") Long userId, @Param("amount") Integer amount);
}
