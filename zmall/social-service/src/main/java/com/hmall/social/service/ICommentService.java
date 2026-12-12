package com.hmall.social.service;

import com.hmall.api.dto.VerifiedReviewDTO;
import com.hmall.api.dto.ReviewReceiptDTO;
import java.util.List;
import com.hmall.api.dto.CommentCreateDTO;
import com.hmall.api.dto.CommentReplyDTO;
import com.hmall.api.vo.CommentStatsVO;
import com.hmall.api.vo.CommentVO;
import com.hmall.common.domain.PageDTO;

public interface ICommentService {

    void createComment(Long userId, CommentCreateDTO dto);

    void saveVerified(Long userId, VerifiedReviewDTO dto);

    List<ReviewReceiptDTO> orderReviews(Long userId, Long orderId);

    PageDTO<CommentVO> queryCommentsByItem(Long itemId, int page, int size);

    PageDTO<CommentVO> queryAllComments(int page, int size, String content);

    void replyComment(Long commentId, CommentReplyDTO dto);

    void hideComment(Long commentId);

    void showComment(Long commentId);

    CommentStatsVO getCommentStats();
}
