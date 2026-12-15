package com.hmall.user.controller;

import com.hmall.common.domain.PageDTO;
import com.hmall.common.enums.UserRole;
import com.hmall.common.utils.UserContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import com.hmall.user.domain.dto.BatchDeleteDTO;
import com.hmall.user.domain.dto.RecordViewDTO;
import com.hmall.user.domain.vo.UserBrowseHistoryVO;
import com.hmall.user.service.IUserBrowseHistoryService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * 用户浏览记录
 * <p>记录/查询/删除浏览记录，前端在商品详情页加载后埋点上报
 */
@Api(tags = "用户浏览记录接口")
@RestController
@RequestMapping("/browse-history")
@RequiredArgsConstructor
@Slf4j
public class UserBrowseHistoryController {

    private final IUserBrowseHistoryService browseHistoryService;
    private final JdbcTemplate jdbc;

    @ApiOperation("分页查询我的浏览记录")
    @GetMapping("/page")
    public PageDTO<UserBrowseHistoryVO> queryMyHistory(
            @RequestParam(value = "pageNo", defaultValue = "1") Integer pageNo,
            @RequestParam(value = "pageSize", defaultValue = "20") Integer pageSize) {
        return browseHistoryService.queryMyHistory(pageNo, pageSize);
    }

    @ApiOperation("记录一次浏览（同一商品已存在则累计次数）")
    @PostMapping
    public void recordView(@RequestBody RecordViewDTO dto) {
        browseHistoryService.recordView(dto.getItemId(), dto.getViewSource(), dto.getViewDuration());
        // Only the explicit detail-page signal counts. Internal item lookups also hit the catalog.
        Long buyer = UserContext.getUser();
        if (buyer == null || buyer <= 0 || dto.getItemId() == null || dto.getItemId() <= 0) return;
        try {
            jdbc.update("INSERT INTO `hm-item`.shop_funnel(merchant_id,item_id,buyer_key,view_day,viewed_at) "
                    + "SELECT i.creater,i.id,UNHEX(SHA2(CONCAT(i.creater,':',u.id),256)),CURRENT_DATE,NOW() "
                    + "FROM `hm-item`.item i JOIN `user` u ON u.id=? AND u.role=? AND u.status=1 "
                    + "WHERE i.id=? AND i.creater>0 AND i.status=1 AND i.item_type=1 "
                    + "ON DUPLICATE KEY UPDATE viewed_at=shop_funnel.viewed_at",
                    buyer, UserRole.CONSUMER, dto.getItemId());
        } catch (DataAccessException unavailable) {
            log.warn("商品浏览统计写入失败，已保留个人浏览记录");
        }
    }

    @ApiOperation("删除单条浏览记录")
    @DeleteMapping("/{id}")
    public void deleteById(@PathVariable("id") Long id) {
        browseHistoryService.deleteById(id);
    }

    @ApiOperation("批量删除浏览记录")
    @DeleteMapping("/batch")
    public void deleteBatch(@RequestBody BatchDeleteDTO dto) {
        browseHistoryService.deleteBatch(dto.getIds());
    }

    @ApiOperation("清空所有浏览记录")
    @DeleteMapping("/clear")
    public void clearAll() {
        browseHistoryService.clearAll();
    }
}
