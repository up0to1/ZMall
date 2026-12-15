package com.hmall.social.controller;

import com.hmall.common.domain.PageDTO;
import com.hmall.api.dto.CommentCreateDTO;
import com.hmall.api.dto.CommentReplyDTO;
import com.hmall.api.vo.CommentStatsVO;
import com.hmall.api.vo.CommentVO;
import com.hmall.common.enums.UserRole;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.api.dto.ReviewReceiptDTO;
import com.hmall.api.dto.VerifiedReviewDTO;
import com.hmall.social.service.impl.ReviewMediaService;
import java.util.List;
import com.hmall.common.utils.UserContext;
import com.hmall.social.service.ICommentService;
import com.hmall.social.domain.FollowUpTarget;
import lombok.Data;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import javax.servlet.http.HttpServletRequest;

@Api(tags = "商品评价接口")
@RestController
@RequestMapping("/comments")
@RequiredArgsConstructor
public class CommentController {

    private final ICommentService commentService;

    private final ReviewMediaService media;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;

    // ========== 前台接口 ==========

    @ApiOperation("用户提交评价")
    @PostMapping
    public void createComment(@RequestBody CommentCreateDTO dto) {
        Long userId = UserContext.getUser();
        commentService.createComment(userId, dto);
    }

    @Data
    public static class FollowUpBody {
        private Long orderId;
        private Long orderDetailId;
        private String content;
    }

    @PostMapping("/follow-up")
    public void followUp(@RequestBody FollowUpBody body) {
        requireConsumer();
        commentService.followUp(body.orderId, body.orderDetailId, body.content);
    }

    @GetMapping("/mine/{itemId}")
    public List<FollowUpTarget> followUpTargets(@PathVariable("itemId") Long itemId) {
        requireConsumer();
        return commentService.followUpTargets(itemId);
    }

    private void requireConsumer() {
        Long account = UserContext.getUser();
        if (account == null || account <= 0 || jdbc.queryForList(
                "SELECT id FROM `hm-user`.`user` WHERE id=? AND role=? AND status=1",
                Long.class, account, UserRole.CONSUMER).isEmpty()) {
            throw new ForbiddenException("请使用买家账号");
        }
    }

    @ApiOperation("查询商品评价列表（前台展示）")
    @GetMapping("/item/{itemId}")
    public PageDTO<CommentVO> queryByItem(
            @PathVariable("itemId") Long itemId,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "10") int size) {
        return commentService.queryCommentsByItem(itemId, page, size);
    }

    // Internal-only, gateway blocks external callers.
    @GetMapping("/internal/order/{orderId}")
    public List<ReviewReceiptDTO> orderReviews(@PathVariable Long orderId) {
        return commentService.orderReviews(UserContext.getUser(), orderId);
    }

    @PostMapping("/internal/verified")
    public void saveVerified(@RequestBody VerifiedReviewDTO dto) {
        commentService.saveVerified(UserContext.getUser(), dto);
    }

    // ========== 后台管理接口 ==========

    @ApiOperation("商家后台-查询本店评价")
    @GetMapping("/admin/page")
    public PageDTO<CommentVO> queryAllComments(
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "10") int size,
            @RequestParam(value = "content", required = false) String content,
            HttpServletRequest request) {
        requireMerchant(request);
        return commentService.queryAllComments(page, size, content);
    }

    @ApiOperation("商家后台-回复评价")
    @PutMapping("/admin/{id}/reply")
    public void replyComment(@PathVariable("id") Long id, @RequestBody CommentReplyDTO dto,
                             HttpServletRequest request) {
        requireMerchant(request);
        commentService.replyComment(id, dto);
    }

    @ApiOperation("商家后台-隐藏评价")
    @PutMapping("/admin/{id}/hide")
    public void hideComment(@PathVariable("id") Long id, HttpServletRequest request) {
        requireMerchant(request);
        commentService.hideComment(id);
    }

    @ApiOperation("商家后台-显示评价")
    @PutMapping("/admin/{id}/show")
    public void showComment(@PathVariable("id") Long id, HttpServletRequest request) {
        requireMerchant(request);
        commentService.showComment(id);
    }

    @ApiOperation("商家后台-评价统计")
    @GetMapping("/admin/stats")
    public CommentStatsVO getCommentStats(HttpServletRequest request) {
        requireMerchant(request);
        return commentService.getCommentStats();
    }

    private void requireMerchant(HttpServletRequest request) {
        Long scope = UserContext.getUser();
        // The gateway replaces both headers after checking the JWT role or store authorization.
        if (scope == null || !(String.valueOf(UserRole.MERCHANT_ADMIN).equals(request.getHeader("user-role"))
                || scope.toString().equals(request.getHeader("source-store-id")))) {
            throw new ForbiddenException("需要商家权限");
        }
    }

    @ApiOperation("文件上传（评价图片）")
    @PostMapping("/upload")
    public String uploadFile(@RequestParam("file") MultipartFile file) {
        return media.upload(UserContext.getUser(), file);
    }
}
