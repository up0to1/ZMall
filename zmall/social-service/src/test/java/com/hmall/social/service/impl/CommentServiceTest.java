package com.hmall.social.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.api.client.ItemClient;
import com.hmall.api.client.TradeClient;
import com.hmall.api.dto.VerifiedReviewDTO;
import com.hmall.common.utils.UserContext;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.exception.CommonException;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.social.domain.po.Comment;
import com.hmall.social.mapper.CommentMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CommentServiceTest {
    private final CommentMapper mapper = mock(CommentMapper.class);
    private final ItemClient items = mock(ItemClient.class);
    private final ReviewMediaService media = mock(ReviewMediaService.class);
    private final CommentServiceImpl service = new CommentServiceImpl(mapper, items, mock(TradeClient.class), media);

    @BeforeAll static void initTable() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), ""), Comment.class);
    }
    @AfterEach void clear() { UserContext.removeUser(); }

    @Test void publicProjectionKeepsContentWithoutBuyerOrOrderIdentifiers() throws Exception {
        Page<Comment> page = new Page<>(1, 10);
        page.setTotal(1); page.setRecords(List.of(new Comment().setId(11L).setItemId(21L)
                .setOrderId(31L).setOrderDetailId(41L).setUserId(51L).setMerchantId(61L)
                .setContent("面料舒适").setRating(5).setReply("谢谢").setFollowUp("洗后不掉色")));
        when(mapper.selectPage(any(Page.class), any(LambdaQueryWrapper.class))).thenReturn(page);
        var result = service.queryCommentsByItem(21L, 1, 10);
        var json = new ObjectMapper().valueToTree(result.getList().get(0));
        assertFalse(json.has("userId")); assertFalse(json.has("orderId"));
        assertFalse(json.has("orderDetailId")); assertFalse(json.has("merchantId"));
        assertEquals("匿名买家", json.get("displayName").asText());
        assertEquals("面料舒适", json.get("content").asText());
        assertEquals("洗后不掉色", json.get("followUp").asText());
        assertEquals("谢谢", json.get("reply").asText());
        verifyNoInteractions(items);
    }

    @Test void followUpBindsSessionOwnerAndRejectsDuplicateOrMissingLine() {
        assertThrows(ForbiddenException.class, () -> service.followUp(1L, 101L, "试穿合适"));
        UserContext.setUser(10L);
        assertThrows(BadRequestException.class, () -> service.followUp(1L, 101L, " "));
        assertThrows(BadRequestException.class, () -> service.followUp(1L, 101L, "长".repeat(1025)));
        verifyNoInteractions(mapper);
        when(mapper.appendOnce(10L, 1L, 101L, "试穿合适")).thenReturn(1, 0);
        service.followUp(1L, 101L, " 试穿合适 ");
        assertThrows(CommonException.class, () -> service.followUp(1L, 101L, "试穿合适"));
        UserContext.setUser(11L);
        assertThrows(CommonException.class, () -> service.followUp(1L, 101L, "试穿合适"));
        verify(mapper).appendOnce(11L, 1L, 101L, "试穿合适");
    }

    @Test void identicalPersistedReviewRetryDoesNotInsertOrClaimImagesAgain() {
        UserContext.setUser(10L);
        VerifiedReviewDTO input = new VerifiedReviewDTO();
        input.setOrderId(1L); input.setOrderDetailId(101L); input.setItemId(21L);
        input.setSkuId(31L); input.setMerchantId(7L); input.setItemName("衬衣 / 白 M");
        input.setContent("尺码合适"); input.setRating(5); input.setImages("[]");
        when(media.normalize(input)).thenReturn(List.of());
        when(mapper.selectOne(any())).thenReturn(new Comment().setOrderId(1L).setOrderDetailId(101L)
                .setItemId(21L).setSkuId(31L).setUserId(10L).setMerchantId(7L)
                .setContent("尺码合适").setRating(5).setImages("[]"));
        service.saveVerified(10L, input);
        verify(mapper, never()).insert(any());
        verify(media, never()).claim(anyLong(), anyLong(), anyList());
    }
}
