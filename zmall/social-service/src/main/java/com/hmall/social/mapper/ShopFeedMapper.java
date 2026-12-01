package com.hmall.social.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hmall.social.domain.po.ShopFeed;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface ShopFeedMapper extends BaseMapper<ShopFeed> {
    @Insert("INSERT INTO shop_feed_publish_request (shop_id, request_key, payload_hash, feed_id) "
            + "VALUES (#{shopId}, #{key}, #{hash}, #{feedId}) ON DUPLICATE KEY UPDATE request_key = request_key")
    void registerPublishRequest(@Param("shopId") long shopId, @Param("key") String key,
                                @Param("hash") String hash, @Param("feedId") long feedId);

    @Select("SELECT feed_id FROM shop_feed_publish_request WHERE shop_id = #{shopId} "
            + "AND request_key = #{key} AND payload_hash = #{hash} FOR UPDATE")
    Long findMatchingPublishRequest(@Param("shopId") long shopId, @Param("key") String key,
                                    @Param("hash") String hash);
}
