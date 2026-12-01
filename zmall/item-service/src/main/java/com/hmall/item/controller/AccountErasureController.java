package com.hmall.item.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.service.FileStorageStrategy;
import com.hmall.item.domain.po.AiOutfitRecord;
import com.hmall.item.domain.po.AiTask;
import com.hmall.item.mapper.AiOutfitRecordMapper;
import com.hmall.item.mapper.AiTaskMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashSet;
import java.util.Set;

/** Purges consumer-owned AI outfit history and its private result/selfie files. */
@RestController
@RequestMapping("/items/internal/users")
@RequiredArgsConstructor
public class AccountErasureController {
    private final AiTaskMapper aiTaskMapper;
    private final AiOutfitRecordMapper outfitRecordMapper;
    private final ObjectMapper objectMapper;
    private final FileStorageStrategy fileStorageStrategy;
    private final StringRedisTemplate redisTemplate;

    @DeleteMapping("/{userId}/ai-data")
    @Transactional(rollbackFor = Exception.class)
    public void erase(@PathVariable Long userId) {
        if (userId == null || userId <= 0) throw new BadRequestException("用户ID无效");
        Set<String> paths = new LinkedHashSet<>();
        for (AiOutfitRecord record : outfitRecordMapper.selectList(new LambdaQueryWrapper<AiOutfitRecord>()
                .eq(AiOutfitRecord::getUserId, userId))) {
            add(paths, record.getVtonResultUrl());
            add(paths, record.getUserPhotoUrl());
        }
        for (AiTask task : aiTaskMapper.selectList(new LambdaQueryWrapper<AiTask>().eq(AiTask::getUserId, userId))) {
            collectJsonPaths(task.getResultUrls(), paths);
            collectPrivateInputPaths(task.getInputParams(), paths);
            add(paths, task.getPostProcessedImageUrl());
        }
        Set<String> photoUrlKeys = redisTemplate.keys("ai:photo:session:url:" + userId + ":*");
        if (photoUrlKeys != null) {
            for (String key : photoUrlKeys) add(paths, redisTemplate.opsForValue().get(key));
        }
        // File deletion is idempotent; if any provider fails, rows remain and the admin can retry.
        for (String path : paths) {
            if (fileStorageStrategy.owns(path)) fileStorageStrategy.delete(path);
        }
        Set<String> photoSessionKeys = redisTemplate.keys("ai:photo:session:" + userId + ":*");
        Set<String> allPhotoKeys = new LinkedHashSet<>();
        if (photoSessionKeys != null) allPhotoKeys.addAll(photoSessionKeys);
        if (photoUrlKeys != null) allPhotoKeys.addAll(photoUrlKeys);
        if (!allPhotoKeys.isEmpty()) redisTemplate.delete(allPhotoKeys);
        outfitRecordMapper.delete(new LambdaQueryWrapper<AiOutfitRecord>().eq(AiOutfitRecord::getUserId, userId));
        aiTaskMapper.delete(new LambdaQueryWrapper<AiTask>().eq(AiTask::getUserId, userId));
    }

    private void collectJsonPaths(String json, Set<String> paths) {
        if (!StringUtils.hasText(json)) return;
        try {
            collect(objectMapper.readTree(json), paths);
        } catch (Exception malformed) {
            throw new BadRequestException("AI 图片记录格式异常，无法安全完成数据删除", malformed);
        }
    }

    private void collect(JsonNode node, Set<String> paths) {
        if (node == null) return;
        if (node.isTextual()) add(paths, node.asText());
        else if (node.isArray()) node.forEach(child -> collect(child, paths));
    }

    private void collectPrivateInputPaths(String json, Set<String> paths) {
        if (!StringUtils.hasText(json)) return;
        try {
            collectNamedPrivatePaths(objectMapper.readTree(json), paths);
        } catch (Exception malformed) {
            throw new BadRequestException("AI 任务输入数据格式异常，无法安全完成数据删除", malformed);
        }
    }

    private void collectNamedPrivatePaths(JsonNode node, Set<String> paths) {
        if (node == null) return;
        if (node.isObject()) {
            node.fields().forEachRemaining(entry -> {
                String key = entry.getKey();
                JsonNode value = entry.getValue();
                if (("uploadedModelUrl".equals(key) || "userPhotoUrl".equals(key) || "photoUrl".equals(key))
                        && value.isTextual()) add(paths, value.asText());
                else collectNamedPrivatePaths(value, paths);
            });
        } else if (node.isArray()) {
            node.forEach(child -> collectNamedPrivatePaths(child, paths));
        }
    }

    private void add(Set<String> paths, String path) {
        if (StringUtils.hasText(path)) paths.add(path.trim());
    }
}
