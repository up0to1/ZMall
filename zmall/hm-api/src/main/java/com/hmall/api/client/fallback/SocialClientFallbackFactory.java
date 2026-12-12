package com.hmall.api.client.fallback;

import com.hmall.api.client.SocialClient;
import com.hmall.api.vo.FansVO;
import com.hmall.api.vo.FeedVO;
import com.hmall.api.vo.CommentVO;
import com.hmall.api.vo.CommentStatsVO;
import com.hmall.api.dto.*;
import com.hmall.common.domain.PageDTO;
import com.hmall.common.exception.BizIllegalException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.openfeign.FallbackFactory;

@Slf4j
public class SocialClientFallbackFactory implements FallbackFactory<SocialClient> {

    @Override
    public SocialClient create(Throwable cause) {
        return new SocialClient() {
            @Override
            public PageDTO<FansVO> queryFansPage(int page, int size) {
                log.error("远程调用SocialClient#queryFansPage方法出现异常", cause);
                return new PageDTO<>();
            }

            @Override
            public FansStatsDTO getFansStats() {
                log.error("远程调用SocialClient#getFansStats方法出现异常", cause);
                return new FansStatsDTO();
            }

            @Override
            public void deleteFeed(Long feedId) {
                log.error("远程调用SocialClient#deleteFeed方法出现异常，参数：feedId={}", feedId, cause);
                throw new BizIllegalException("社交服务不可用，删除动态失败", cause);
            }

            @Override
            public PageDTO<FeedVO> queryFeedPage(int page, int size) {
                log.error("远程调用SocialClient#queryFeedPage方法出现异常", cause);
                return new PageDTO<>();
            }

            @Override
            public Long publishFeed(ShopFeedDTO feedDTO) {
                log.error("远程调用SocialClient#publishFeed方法出现异常", cause);
                throw new BizIllegalException("社交服务不可用，发布动态失败", cause);
            }

            @Override
            public java.util.List<ReviewReceiptDTO> orderReviews(Long orderId) {
                throw new com.hmall.common.exception.CommonException("评价状态暂不可用", cause, 503);
            }

            @Override
            public void saveVerifiedReview(VerifiedReviewDTO dto) {
                throw new com.hmall.common.exception.CommonException("评价提交暂未确认，请刷新订单后重试", cause, 503);
            }

            @Override
            public PageDTO<CommentVO> queryCommentPage(int page, int size) {
                log.error("远程调用SocialClient#queryCommentPage方法出现异常", cause);
                return new PageDTO<>();
            }

            @Override
            public void replyComment(Long id, CommentReplyDTO dto) {
                log.error("远程调用SocialClient#replyComment方法出现异常，参数：id={}", id, cause);
                throw new BizIllegalException("社交服务不可用，回复评价失败", cause);
            }

            @Override
            public void hideComment(Long id) {
                log.error("远程调用SocialClient#hideComment方法出现异常，参数：id={}", id, cause);
                throw new BizIllegalException("社交服务不可用，隐藏评价失败", cause);
            }

            @Override
            public void showComment(Long id) {
                log.error("远程调用SocialClient#showComment方法出现异常，参数：id={}", id, cause);
                throw new BizIllegalException("社交服务不可用，显示评价失败", cause);
            }

            @Override
            public CommentStatsVO getCommentStats() {
                log.error("远程调用SocialClient#getCommentStats方法出现异常", cause);
                return new CommentStatsVO();
            }

            @Override
            public String getShopNameByUserId(Long userId) {
                log.error("远程调用SocialClient#getShopNameByUserId方法出现异常，参数：userId={}", userId, cause);
                // 降级返回 null，调用方（AI 模特图水印）会跳过水印逻辑
                return null;
            }

            @Override
            public void eraseUserSocialData(Long userId) {
                log.error("远程调用SocialClient#eraseUserSocialData方法出现异常，参数：{}", userId, cause);
                throw new BizIllegalException("社交服务不可用，无法完成用户数据删除", cause);
            }
        };
    }
}
