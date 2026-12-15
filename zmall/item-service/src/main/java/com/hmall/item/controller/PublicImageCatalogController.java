package com.hmall.item.controller;

import com.hmall.common.domain.PageDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/items")
@RequiredArgsConstructor
public class PublicImageCatalogController {

    private static final Pattern CURSOR = Pattern.compile("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}:(0|[1-9][0-9]{0,18})");
    private final JdbcTemplate jdbc;

    @GetMapping(value = "/page", params = {"imageBrowse=true", "imageFeed=true"})
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ResponseEntity<Map<String, Object>> imageFeed(
            @RequestParam(name = "after", required = false) String after,
            @RequestParam(name = "through", required = false) String through,
            @RequestParam(name = "pageSize", defaultValue = "48") int pageSize) {
        if (pageSize < 1 || pageSize > 100 || (after == null && through != null)
                || (after != null && !CURSOR.matcher(after).matches())
                || (through != null && !CURSOR.matcher(through).matches())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "图片目录游标参数无效");
        }
        Map<String, Object> state = jdbc.queryForMap("SELECT epoch,revision FROM public_image_catalog_head WHERE singleton=1");
        String epoch = state.get("epoch") + ":";
        long head = ((Number) state.get("revision")).longValue();
        String watermark = epoch + head;
        List<Map<String, Object>> rows = List.of();
        String next = watermark;
        if (after != null) {
            long previous = readRevision(after);
            if (!after.startsWith(epoch) || previous > head || (through != null && !through.equals(watermark))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "图片目录游标已失效");
            }
            rows = jdbc.queryForList(
                    "SELECT c.item_id AS id,c.revision AS change_revision,"
                    + "i.status,i.name,i.image,i.creater,"
                    + "i.catalog_revision "
                    + "FROM public_image_catalog_change c LEFT JOIN item i ON i.id=c.item_id AND i.status=1 "
                    + "WHERE c.revision>? AND c.revision<=? ORDER BY c.revision LIMIT ?",
                    previous, head, pageSize);
            if (!rows.isEmpty()) next = epoch + rows.get(rows.size() - 1).get("change_revision");
            else if (previous < head) throw new ResponseStatusException(HttpStatus.CONFLICT, "图片目录游标不连续");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(Map.of("feed_version", 1, "head", watermark, "next", next, "changes", rows,
                        "sku_snapshot_required", true));
    }

    private static long readRevision(String cursor) {
        try {
            return Long.parseLong(cursor.substring(cursor.indexOf(':') + 1));
        } catch (NumberFormatException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "图片目录游标参数无效");
        }
    }

    @GetMapping(value = "/page", params = "imageBrowse=true")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PageDTO<Map<String, Object>> browse(
            @RequestParam(name = "pageNo", defaultValue = "1") int pageNo,
            @RequestParam(name = "pageSize", defaultValue = "48") int pageSize) {
        if (pageNo < 1 || pageNo > 1024 || pageSize < 1 || pageSize > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "图片目录分页参数无效");
        }
        long total = jdbc.queryForObject("SELECT COUNT(*) FROM item WHERE status=1", Long.class);
        long pages = total / pageSize + (total % pageSize == 0 ? 0 : 1);
        int offset = (pageNo - 1) * pageSize;
        List<Map<String, Object>> products = jdbc.queryForList(
                "SELECT id,name,image,main_images,detail_images,creater,status,price,category,brand,"
                + "CASE WHEN item_type=1 AND EXISTS (SELECT 1 FROM sku WHERE spu_id=item.id) "
                + "THEN EXISTS (SELECT 1 FROM sku WHERE spu_id=item.id AND status=1 AND stock>0) "
                + "WHEN stock>0 THEN 1 ELSE 0 END AS in_stock,"
                + "catalog_revision FROM item WHERE status=1 ORDER BY id LIMIT ? OFFSET ?",
                pageSize, offset);
        if (products.isEmpty()) return PageDTO.of(total, pages, products);
        Object[] ids = products.stream().map(product -> product.get("id")).toArray();
        String placeholders = String.join(",", Collections.nCopies(ids.length, "?"));
        List<Map<String, Object>> variants = jdbc.queryForList(
                "SELECT s.id AS sku_id,s.spu_id,s.image,s.price,CAST(s.status AS SIGNED) AS status,s.revision,"
                + "CASE WHEN s.stock>0 THEN 1 ELSE 0 END AS in_stock "
                + "FROM sku s JOIN item i ON i.id=s.spu_id AND i.item_type=1 AND i.status=1 "
                + "WHERE s.status=1 AND s.spu_id IN (" + placeholders + ") ORDER BY s.spu_id,s.id", ids);
        Map<Long, List<Map<String, Object>>> grouped = new HashMap<>();
        for (Map<String, Object> variant : variants) {
            long owner = ((Number) variant.get("spu_id")).longValue();
            grouped.computeIfAbsent(owner, ignored -> new ArrayList<>()).add(variant);
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> product : products) {
            Map<String, Object> entry = new HashMap<>(product);
            long productId = ((Number) product.get("id")).longValue();
            entry.put("skus", grouped.getOrDefault(productId, List.of()));
            result.add(entry);
        }
        return PageDTO.of(total, pages, result);
    }
}
