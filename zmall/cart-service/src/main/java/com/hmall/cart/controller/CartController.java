package com.hmall.cart.controller;



import com.hmall.api.dto.OrderDetailDTO;
import com.hmall.api.dto.CartBatchDTO;
import com.hmall.cart.domain.dto.CartFormDTO;
import com.hmall.cart.domain.po.Cart;
import com.hmall.cart.domain.vo.CartVO;
import com.hmall.cart.service.ICartService;
import com.hmall.common.exception.UnauthorizedException;
import com.hmall.common.utils.UserContext;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiImplicitParam;
import io.swagger.annotations.ApiOperation;
import io.swagger.annotations.ApiParam;
import lombok.RequiredArgsConstructor;
import org.apache.ibatis.annotations.Param;
import org.springframework.web.bind.annotation.*;

import javax.validation.Valid;
import java.util.List;

@Api(tags = "购物车相关接口")
@RestController
@RequestMapping("/carts")
@RequiredArgsConstructor
public class CartController {
    private final ICartService cartService;
    private final com.hmall.cart.service.OutfitCartAcceptanceService outfitCartAcceptance;

    @PostMapping("/internal/outfit-records/{recordId}")
    public void acceptOutfitCart(@PathVariable Long recordId) {
        outfitCartAcceptance.accept(requireCurrentUser(), recordId);
    }

    @PostMapping("/internal/checkout")
    public void checkoutRows(@RequestBody List<OrderDetailDTO> rows) {
        cartService.checkoutRows(requireCurrentUser(), rows);
    }

    @ApiOperation("添加商品到购物车")
    @PostMapping
    public void addItem2Cart(@Valid @RequestBody CartFormDTO cartFormDTO){
        cartService.addItem2Cart(cartFormDTO);
    }

    @ApiOperation("套装批量加购（AI 随心搭推荐后一键加购多件商品）")
    @PostMapping("/batch")
    public void batchAdd2Cart(@Valid @RequestBody CartBatchDTO dto){
        // P1-11修复：透传 bundleId 到 service 层，写入 cart.bundle_id 用于看板统计套装加购转化率
        cartService.batchAdd2Cart(dto.getItemIds(), dto.getBundleId());
    }

    @ApiOperation("更新购物车数据")
    @PutMapping
    public void updateCart(@RequestBody Cart cart){
        Long userId = requireCurrentUser();
        Cart existing = cart == null || cart.getId() == null ? null : cartService.getById(cart.getId());
        if (existing == null || !userId.equals(existing.getUserId())) {
            throw new UnauthorizedException("购物车条目不存在或不属于当前用户");
        }
        // Only quantity is mutable from this endpoint; never trust caller-supplied ownership or price fields.
        Cart update = new Cart().setId(existing.getId()).setUserId(userId).setNum(cart.getNum());
        cartService.updateById(update);
    }

    @ApiOperation("删除购物车中商品")
    @DeleteMapping("{id}")
    public void deleteCartItem(@Param ("购物车条目id")@PathVariable("id") Long id){
        Long userId = requireCurrentUser();
        Cart existing = id == null ? null : cartService.getById(id);
        if (existing == null || !userId.equals(existing.getUserId())) {
            throw new UnauthorizedException("购物车条目不存在或不属于当前用户");
        }
        cartService.removeById(id);
    }

    @ApiOperation("查询购物车列表")
    @GetMapping
    public List<CartVO> queryMyCarts(){
        return cartService.queryMyCarts();
    }

    @ApiOperation("批量删除购物车中商品")
    @ApiImplicitParam(name = "ids", value = "购物车条目id集合")
    @DeleteMapping
    public void deleteCartItemByIds(@RequestParam("ids") List<Long> ids){
        cartService.removeByItemIds(ids);
    }

    @ApiOperation("查询用户购物车所有 item_id 去重列表（用于排除已在购物车中的商品）")
    @GetMapping("/my-item-ids")
    public List<Long> queryMyCartItemIds(
            @ApiParam("可选当前用户ID；若提供必须与登录身份一致")
            @RequestParam(value = "userId", required = false) Long userId) {
        Long currentUserId = requireCurrentUser();
        if (userId != null && !userId.equals(currentUserId)) {
            throw new UnauthorizedException("无权查询其他用户的购物车");
        }
        return cartService.queryMyCartItemIds(currentUserId);
    }

    /** Internal recommendation helper. The gateway blocks /carts/internal/** from external callers. */
    @GetMapping("/internal/user/{userId}/item-ids")
    public List<Long> queryUserCartItemIdsInternal(@PathVariable("userId") Long userId) {
        if (userId == null || userId <= 0) {
            throw new IllegalArgumentException("用户ID无效");
        }
        return cartService.queryMyCartItemIds(userId);
    }

    /** Internal idempotent account-erasure hook; blocked by the gateway from external callers. */
    @DeleteMapping("/internal/users/{userId}")
    public void eraseUserCart(@PathVariable("userId") Long userId) {
        if (userId == null || userId <= 0) throw new IllegalArgumentException("用户ID无效");
        cartService.lambdaUpdate().eq(Cart::getUserId, userId).remove();
    }

    private Long requireCurrentUser() {
        Long userId = UserContext.getUser();
        if (userId == null || userId <= 0) {
            throw new UnauthorizedException("请先登录");
        }
        return userId;
    }
}
