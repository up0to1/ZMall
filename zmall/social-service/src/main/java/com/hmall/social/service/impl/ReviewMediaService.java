package com.hmall.social.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.api.dto.CommentCreateDTO;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.common.service.FileStorageStrategy;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Only server-created objects belonging to this buyer may be attached to a review. */
@Service
@RequiredArgsConstructor
public class ReviewMediaService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final FileStorageStrategy storage;

    public String upload(Long userId, MultipartFile file) {
        requireBuyer(userId);
        if (file == null || file.isEmpty() || file.getSize() > 5 * 1024 * 1024) {
            throw new BadRequestException("请选择5MB以内的评价图片");
        }
        // Decode bounded raster images, then re-encode to remove embedded metadata and non-image data.
        byte[] png;
        try (ImageInputStream stream = ImageIO.createImageInputStream(new ByteArrayInputStream(file.getBytes()))) {
            if (stream == null) throw new BadRequestException("图片格式无效");
            Iterator<ImageReader> readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw new BadRequestException("仅支持 JPG、PNG 或 GIF 图片");
            ImageReader reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || (long) width * height > 16_000_000L) {
                    throw new BadRequestException("图片尺寸过大");
                }
                String format = reader.getFormatName().toLowerCase(Locale.ROOT);
                if (!Set.of("jpeg", "jpg", "png", "gif").contains(format)) throw new BadRequestException("仅支持 JPG、PNG 或 GIF 图片");
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                if (!ImageIO.write(reader.read(0), "png", out) || out.size() > 5 * 1024 * 1024) {
                    throw new BadRequestException("处理后的图片超过5MB，请缩小后重试");
                }
                png = out.toByteArray();
            } finally {
                reader.dispose();
            }
        } catch (IOException e) {
            throw new BadRequestException("图片读取失败", e);
        }
        String path = storage.upload(png, "review.png", "image/png", "comments");
        try {
            jdbc.update("INSERT INTO comment_upload(path_hash,path,user_id) VALUES(?,?,?)", hash(path), path, userId);
        } catch (RuntimeException e) {
            storage.delete(path);
            throw e;
        }
        return path;
    }

    public List<String> normalize(CommentCreateDTO dto) {
        if (dto == null || dto.getOrderId() == null || dto.getOrderId() <= 0 || dto.getOrderDetailId() == null
                || dto.getOrderDetailId() <= 0 || dto.getItemId() == null || dto.getItemId() <= 0
                || (dto.getSkuId() != null && dto.getSkuId() <= 0)) throw new BadRequestException("评价商品信息不完整");
        String content = dto.getContent() == null ? "" : dto.getContent().strip();
        if (content.isEmpty() || content.length() > 1024) throw new BadRequestException("请输入1–1024字评价内容");
        if (dto.getRating() == null || dto.getRating() < 1 || dto.getRating() > 5) throw new BadRequestException("评分必须为1–5星");
        List<String> paths = new ArrayList<>();
        if (dto.getImages() != null && !dto.getImages().isBlank()) {
            if (dto.getImages().length() > 2048) throw new BadRequestException("评价图片信息过长");
            try {
                JsonNode root = json.readTree(dto.getImages());
                if (root == null || !root.isArray() || root.size() > 3) throw new BadRequestException("最多上传3张评价图片");
                for (JsonNode node : root) {
                    if (!node.isTextual() || node.asText().length() > 512 || !storage.owns(node.asText()) || paths.contains(node.asText())) {
                        throw new BadRequestException("评价图片无效");
                    }
                    paths.add(node.asText());
                }
            } catch (JsonProcessingException e) {
                throw new BadRequestException("评价图片格式无效", e);
            }
        }
        dto.setContent(content);
        try { dto.setImages(json.writeValueAsString(paths)); }
        catch (JsonProcessingException e) { throw new IllegalStateException(e); }
        return paths;
    }

    /** Caller holds the social transaction when claiming new attachments. */
    public void claim(Long buyer, Long commentId, List<String> paths) {
        requireBuyer(buyer);
        List<String> ordered = new ArrayList<>(paths);
        Collections.sort(ordered);
        for (String path : ordered) {
            int changed = jdbc.update("UPDATE comment_upload SET comment_id=? WHERE path_hash=? AND path=? AND user_id=? AND comment_id IS NULL",
                    commentId, hash(path), path, buyer);
            if (changed != 1) throw new BadRequestException("请使用本人尚未提交的评价图片");
        }
    }

    public static void requireBuyer(Long userId) {
        if (userId == null || userId <= 0) throw new ForbiddenException("请先登录");
    }

    private static String hash(String path) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(path.getBytes(StandardCharsets.UTF_8));
            StringBuilder value = new StringBuilder(64);
            for (byte part : digest) value.append(String.format("%02x", part & 0xff));
            return value.toString();
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
