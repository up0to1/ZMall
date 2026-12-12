package com.hmall.social.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.service.FileStorageStrategy;
import com.hmall.social.domain.po.Comment;
import com.hmall.social.domain.po.ShopFollow;
import com.hmall.social.mapper.CommentMapper;
import com.hmall.social.mapper.ShopFollowMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashSet;
import java.util.Set;

/** Deletes user-authored social content and user-uploaded comment images. */
@RestController
@RequestMapping("/comments/internal/users")
@RequiredArgsConstructor
public class AccountErasureController {
    private final CommentMapper commentMapper;
    private final ShopFollowMapper shopFollowMapper;
    private final ObjectMapper objectMapper;
    private final FileStorageStrategy fileStorageStrategy;
    private final JdbcTemplate jdbc;

    @DeleteMapping("/{userId}")
    @Transactional(rollbackFor = Exception.class)
    public void erase(@PathVariable Long userId) {
        if (userId == null || userId <= 0) throw new BadRequestException("用户ID无效");
        Set<String> imagePaths = new LinkedHashSet<>(jdbc.queryForList(
                "SELECT path FROM comment_upload WHERE user_id=? FOR UPDATE", String.class, userId));
        for (Comment comment : commentMapper.selectList(new LambdaQueryWrapper<Comment>()
                .eq(Comment::getUserId, userId))) {
            collectImagePaths(comment.getImages(), imagePaths);
        }
        for (String path : imagePaths) {
            if (!fileStorageStrategy.owns(path) || !path.matches("(?:.*/)?comments/[a-zA-Z0-9_.-]+")) continue;
            Integer shared = commentMapper.selectCount(new LambdaQueryWrapper<Comment>()
                    .ne(Comment::getUserId, userId).apply("LOCATE({0}, images) > 0", path));
            Integer registeredElsewhere = jdbc.queryForObject("SELECT COUNT(*) FROM comment_upload WHERE path=? AND user_id<>?",
                    Integer.class, path, userId);
            if (shared == 0 && registeredElsewhere != null && registeredElsewhere == 0) fileStorageStrategy.delete(path);
        }
        jdbc.update("DELETE FROM comment_upload WHERE user_id=?", userId);
        commentMapper.delete(new LambdaQueryWrapper<Comment>().eq(Comment::getUserId, userId));
        shopFollowMapper.delete(new LambdaQueryWrapper<ShopFollow>().eq(ShopFollow::getUserId, userId));
    }

    private void collectImagePaths(String json, Set<String> paths) {
        if (!StringUtils.hasText(json)) return;
        try {
            JsonNode root = objectMapper.readTree(json);
            collectText(root, paths);
        } catch (Exception malformed) {
            throw new BadRequestException("用户评价图片数据格式异常，无法安全完成数据删除", malformed);
        }
    }

    private void collectText(JsonNode node, Set<String> paths) {
        if (node == null) return;
        if (node.isTextual() && StringUtils.hasText(node.asText())) paths.add(node.asText());
        else if (node.isArray()) node.forEach(child -> collectText(child, paths));
    }
}
