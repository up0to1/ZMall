package com.hmall.social.service.impl;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hmall.common.domain.PageDTO;
import com.hmall.api.dto.CommentCreateDTO;
import com.hmall.api.dto.CommentReplyDTO;
import com.hmall.api.dto.ItemDTO;
import com.hmall.api.client.ItemClient;
import com.hmall.api.client.TradeClient;
import com.hmall.api.dto.ReviewReceiptDTO;
import com.hmall.api.dto.VerifiedReviewDTO;
import com.hmall.common.exception.CommonException;
import java.util.Objects;
import org.springframework.dao.DuplicateKeyException;
import com.hmall.api.vo.CommentStatsVO;
import com.hmall.api.vo.CommentVO;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.common.utils.UserContext;
import com.hmall.social.domain.po.Comment;
import com.hmall.social.domain.FollowUpTarget;
import com.hmall.social.mapper.CommentMapper;
import com.hmall.social.service.ICommentService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class CommentServiceImpl implements ICommentService {

    private final CommentMapper commentMapper;
    private final ItemClient itemClient;
    private final TradeClient tradeClient;
    private final ReviewMediaService media;
    private static final DateTimeFormatter FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Override
    public void createComment(Long userId, CommentCreateDTO dto) {
        ReviewMediaService.requireBuyer(userId);
        if (!Objects.equals(userId, UserContext.getUser())) throw new ForbiddenException("身份无效");
        media.normalize(dto);
        // Do not hold a social DB transaction while trade checks fulfillment and commits the review.
        tradeClient.submitReview(dto);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void saveVerified(Long userId, VerifiedReviewDTO dto) {
        ReviewMediaService.requireBuyer(userId);
        List<String> paths = media.normalize(dto);
        if (!Objects.equals(userId, UserContext.getUser())) throw new ForbiddenException("身份无效");
        if (dto.getMerchantId() == null || dto.getMerchantId() <= 0 || dto.getItemName() == null) {
            throw new BadRequestException("订单商家快照无效");
        }
        Comment existing = findLine(dto.getOrderDetailId());
        if (existing != null) {
            requireSameReview(existing, userId, dto);
            return;
        }
        Comment comment = new Comment()
                .setOrderId(dto.getOrderId()).setItemId(dto.getItemId()).setOrderDetailId(dto.getOrderDetailId())
                .setMerchantId(dto.getMerchantId()).setSkuId(dto.getSkuId()).setItemName(dto.getItemName()).setUserId(userId)
                .setContent(dto.getContent()).setRating(dto.getRating()).setImages(dto.getImages()).setIsHidden(0);
        try {
            commentMapper.insert(comment);
        } catch (DuplicateKeyException duplicate) {
            // The unique line constraint guarantees a single committed row. Retry can then reconcile.
            throw new CommonException("评价已提交或正在处理，请刷新订单后重试", 409);
        }
        media.claim(userId, comment.getId(), paths);
    }

    private Comment findLine(Long lineId) {
        return commentMapper.selectOne(new LambdaQueryWrapper<Comment>().eq(Comment::getOrderDetailId, lineId));
    }

    @Override
    public void followUp(Long orderId, Long orderDetailId, String content) {
        Long buyer = UserContext.getUser();
        ReviewMediaService.requireBuyer(buyer);
        String text = content == null ? "" : content.strip();
        if (orderId == null || orderId <= 0 || orderDetailId == null || orderDetailId <= 0
                || text.isEmpty() || text.length() > 1024) throw new BadRequestException("请选择已评价商品并填写1–1024字追评");
        // A single conditional write is the concurrency boundary. Never change stars or visibility.
        if (commentMapper.appendOnce(buyer, orderId, orderDetailId, text) != 1) {
            throw new CommonException("没有可追加的评价，请刷新后查看", 409);
        }
    }

    @Override
    public List<FollowUpTarget> followUpTargets(Long itemId) {
        Long buyer = UserContext.getUser();
        ReviewMediaService.requireBuyer(buyer);
        if (itemId == null || itemId <= 0) throw new BadRequestException("商品无效");
        return commentMapper.selectList(new LambdaQueryWrapper<Comment>()
                .eq(Comment::getUserId, buyer).eq(Comment::getItemId, itemId)
                .gt(Comment::getOrderDetailId, 0).gt(Comment::getOrderId, 0).gt(Comment::getMerchantId, 0)
                .isNull(Comment::getFollowUp).orderByDesc(Comment::getCreateTime, Comment::getId)
                .select(Comment::getOrderId, Comment::getOrderDetailId, Comment::getItemName, Comment::getCreateTime)
                .last("LIMIT 20")).stream().map(c -> new FollowUpTarget(c.getOrderId().toString(),
                        c.getOrderDetailId().toString(), c.getItemName(),
                        c.getCreateTime() == null ? null : c.getCreateTime().format(FORMATTER))).collect(Collectors.toList());
    }

    private void requireSameReview(Comment existing, Long userId, VerifiedReviewDTO dto) {
        if (!Objects.equals(userId, existing.getUserId()) || !Objects.equals(dto.getOrderId(), existing.getOrderId())
                || !Objects.equals(dto.getItemId(), existing.getItemId()) || !Objects.equals(dto.getMerchantId(), existing.getMerchantId())
                || !Objects.equals(dto.getSkuId(), existing.getSkuId())
                || !Objects.equals(dto.getContent(), existing.getContent()) || !Objects.equals(dto.getRating(), existing.getRating())
                || !Objects.equals(dto.getImages(), existing.getImages())) {
            throw new CommonException("该明细已经评价，请刷新订单", 409);
        }
    }

    @Override
    public List<ReviewReceiptDTO> orderReviews(Long userId, Long orderId) {
        ReviewMediaService.requireBuyer(userId);
        return commentMapper.selectList(new LambdaQueryWrapper<Comment>()
                .eq(Comment::getUserId, userId).eq(Comment::getOrderId, orderId)
                .select(Comment::getOrderDetailId, Comment::getItemId, Comment::getMerchantId, Comment::getFollowUp)).stream().map(comment -> {
            ReviewReceiptDTO receipt = new ReviewReceiptDTO();
            receipt.setOrderDetailId(comment.getOrderDetailId());
            receipt.setItemId(comment.getItemId());
            receipt.setCanFollowUp(comment.getOrderDetailId() != null && comment.getMerchantId() != null
                    && comment.getMerchantId() > 0 && comment.getFollowUp() == null);
            return receipt;
        }).collect(Collectors.toList());
    }

    @Override
    public PageDTO<CommentVO> queryCommentsByItem(Long itemId, int page, int size) {
        LambdaQueryWrapper<Comment> wrapper = new LambdaQueryWrapper<Comment>()
                .eq(Comment::getItemId, itemId)
                .eq(Comment::getIsHidden, 0)
                .orderByDesc(Comment::getCreateTime, Comment::getId);
        Page<Comment> commentPage = commentMapper.selectPage(new Page<>(Math.max(1, page), Math.max(1, Math.min(100, size))), wrapper);
        return toVOPage(commentPage, false);
    }

    @Override
    public PageDTO<CommentVO> queryAllComments(int page, int size, String content) {
        LambdaQueryWrapper<Comment> wrapper = merchantScope()
                .apply(StrUtil.isNotBlank(content), "(LOCATE({0}, content) > 0 OR LOCATE({0}, follow_up) > 0)", content)
                .orderByDesc(Comment::getCreateTime, Comment::getId);
        Page<Comment> commentPage = commentMapper.selectPage(new Page<>(Math.max(1, page), Math.max(1, Math.min(100, size))), wrapper);
        return toVOPage(commentPage, true);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void replyComment(Long commentId, CommentReplyDTO dto) {
        if (dto == null || dto.getReply() == null || dto.getReply().isBlank() || dto.getReply().strip().length() > 200)
            throw new BadRequestException("请输入1–200字回复内容");
        requireOwnComment(commentId);
        commentMapper.updateById(new Comment().setId(commentId)
                .setReply(dto.getReply().strip()).setReplyTime(LocalDateTime.now()));
        log.info("商家回复评价: commentId={}", commentId);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void hideComment(Long commentId) {
        requireOwnComment(commentId);
        commentMapper.updateById(new Comment().setId(commentId).setIsHidden(1));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void showComment(Long commentId) {
        requireOwnComment(commentId);
        commentMapper.updateById(new Comment().setId(commentId).setIsHidden(0));
    }

    private List<Long> currentMerchantItemIds() {
        Long merchantId = UserContext.getUser();
        if (merchantId == null) {
            throw new ForbiddenException("缺少商家身份");
        }
        List<Long> result = itemClient.queryItemIdsByCreater(merchantId);
        if (result == null) throw new CommonException("商品服务暂不可用", 503);
        return result;
    }

    private LambdaQueryWrapper<Comment> merchantScope() {
        Long merchant = UserContext.getUser();
        List<Long> legacyItems = currentMerchantItemIds();
        return new LambdaQueryWrapper<Comment>().and(scope -> {
            scope.eq(Comment::getMerchantId, merchant);
            if (!legacyItems.isEmpty()) scope.or(legacy -> legacy.isNull(Comment::getMerchantId).in(Comment::getItemId, legacyItems));
        });
    }

    private void requireOwnComment(Long commentId) {
        Comment comment = commentMapper.selectById(commentId);
        if (comment == null) {
            throw new BadRequestException("评价不存在");
        }
        Long merchant = UserContext.getUser();
        if (merchant == null || (comment.getMerchantId() != null ? !merchant.equals(comment.getMerchantId())
                : !currentMerchantItemIds().contains(comment.getItemId()))) {
            throw new ForbiddenException("无权管理该评价");
        }
    }

    @Override
    public CommentStatsVO getCommentStats() {
        CommentStatsVO stats = new CommentStatsVO();
        LocalDateTime todayStart = LocalDate.now().atStartOfDay();
        LambdaQueryWrapper<Comment> scope = merchantScope();
        stats.setTotalComments(commentMapper.selectCount(scope));
        stats.setTodayNew(commentMapper.selectCount(scope.clone().ge(Comment::getCreateTime, todayStart)));
        stats.setPendingReply(commentMapper.selectCount(scope.clone().isNull(Comment::getReply)));
        double avg = commentMapper.selectList(scope.select(Comment::getRating)).stream()
                .mapToInt(c -> c.getRating() != null ? c.getRating() : 5)
                .average().orElse(0);
        stats.setAvgRating(Math.round(avg * 10.0) / 10.0);
        return stats;
    }

    private PageDTO<CommentVO> toVOPage(Page<Comment> commentPage, boolean merchant) {
        List<Comment> records = commentPage.getRecords();
        // 批量查询商品名称
        Set<Long> itemIds = records.stream()
                .map(Comment::getItemId)
                .filter(id -> id != null)
                .collect(Collectors.toSet());
        Map<Long, String> itemNameMap = Map.of();
        if (merchant && !itemIds.isEmpty()) {
            try {
                List<ItemDTO> items = itemClient.queryItemByIds(itemIds);
                if (items != null) {
                    itemNameMap = items.stream()
                            .collect(Collectors.toMap(ItemDTO::getId, ItemDTO::getName, (a, b) -> a));
                }
            } catch (Exception e) {
                log.warn("查询商品名称失败", e);
            }
        }
        Map<Long, String> finalItemNameMap = itemNameMap;
        List<CommentVO> list = records.stream().map(c -> {
            CommentVO vo = new CommentVO();
            vo.setId(c.getId());
            vo.setItemId(c.getItemId());
            if (merchant) vo.setItemName(c.getItemName() != null ? c.getItemName() : finalItemNameMap.getOrDefault(c.getItemId(), "历史商品"));
            vo.setDisplayName("匿名买家");
            vo.setContent(c.getContent());
            vo.setFollowUp(c.getFollowUp());
            vo.setFollowUpTime(c.getFollowUpTime() == null ? null : c.getFollowUpTime().format(FORMATTER));
            vo.setRating(c.getRating());
            vo.setImages(c.getImages());
            vo.setReply(c.getReply());
            vo.setReplyTime(c.getReplyTime() != null ? c.getReplyTime().format(FORMATTER) : null);
            if (merchant) vo.setIsHidden(c.getIsHidden());
            vo.setCreateTime(c.getCreateTime() != null ? c.getCreateTime().format(FORMATTER) : null);
            return vo;
        }).collect(Collectors.toList());
        return PageDTO.of(commentPage.getTotal(), commentPage.getPages(), list);
    }
}
