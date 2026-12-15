package com.hmall.social.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hmall.social.domain.po.Comment;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface CommentMapper extends BaseMapper<Comment> {
    @Update("UPDATE `comment` SET follow_up=#{text}, follow_up_time=NOW() "
            + "WHERE order_detail_id=#{line} AND order_id=#{order} AND user_id=#{buyer} "
            + "AND merchant_id>0 AND follow_up IS NULL")
    int appendOnce(@Param("buyer") Long buyer, @Param("order") Long order,
                   @Param("line") Long line, @Param("text") String text);
}
