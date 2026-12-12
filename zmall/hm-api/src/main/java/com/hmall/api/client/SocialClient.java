package com.hmall.api.client;


import com.hmall.common.domain.PageDTO;
import com.hmall.api.client.fallback.SocialClientFallbackFactory;
import com.hmall.api.dto.*;
import com.hmall.api.vo.CommentStatsVO;
import com.hmall.api.vo.CommentVO;
import com.hmall.api.vo.FansVO;
import com.hmall.api.vo.FeedVO;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.*;

@FeignClient(value = "social-service", fallbackFactory = SocialClientFallbackFactory.class)
public interface SocialClient {

    @GetMapping("/shop/fans/page")
    PageDTO<FansVO> queryFansPage(
            @RequestParam("page") int page,
            @RequestParam("size") int size);

    @GetMapping("/shop/fans/stats")
    FansStatsDTO getFansStats();

    @DeleteMapping("/shop/feed/{feedId}")
    void deleteFeed(@PathVariable("feedId") Long feedId);

    @GetMapping("/shop/feed/page")
    PageDTO<FeedVO> queryFeedPage(
            @RequestParam("page") int page,
            @RequestParam("size") int size);

    // ========== Feed 发布 ==========

    @PostMapping("/shop/feed")
    Long publishFeed(@RequestBody ShopFeedDTO feedDTO);

    // ========== Comment 评价 ==========

    @GetMapping("/comments/internal/order/{orderId}")
    java.util.List<ReviewReceiptDTO> orderReviews(@PathVariable("orderId") Long orderId);

    @PostMapping("/comments/internal/verified")
    void saveVerifiedReview(@RequestBody VerifiedReviewDTO dto);

    @GetMapping("/comments/admin/page")
    PageDTO<CommentVO> queryCommentPage(
            @RequestParam("page") int page,
            @RequestParam("size") int size);

    @PutMapping("/comments/admin/{id}/reply")
    void replyComment(@PathVariable("id") Long id, @RequestBody CommentReplyDTO dto);

    @PutMapping("/comments/admin/{id}/hide")
    void hideComment(@PathVariable("id") Long id);

    @PutMapping("/comments/admin/{id}/show")
    void showComment(@PathVariable("id") Long id);

    @GetMapping("/comments/admin/stats")
    CommentStatsVO getCommentStats();

    // ========== 商家店铺名查询（内部接口，供 item-service AI 模特图水印用）==========

    /**
     * 根据商家用户ID查询店铺名
     * 2026-07-19 新增：item-service AiTaskServiceImpl.createSystemModelImage 调用，
     * 给商家上传的模特图加店铺名水印（防滥用）
     */
    @GetMapping("/merchant/profile/shop-name")
    String getShopNameByUserId(@RequestParam("userId") Long userId);

    /** Deletes consumer comments, uploaded comment images and shop follows. */
    @DeleteMapping("/comments/internal/users/{userId}")
    void eraseUserSocialData(@PathVariable("userId") Long userId);
}
