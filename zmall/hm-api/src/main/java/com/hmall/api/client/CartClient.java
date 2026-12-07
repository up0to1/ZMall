package com.hmall.api.client;

import com.hmall.api.dto.OrderDetailDTO;
import com.hmall.api.client.fallback.CartClientFallbackFactory;
import com.hmall.api.dto.CartBatchDTO;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import java.util.Collection;
import java.util.List;


@FeignClient(value = "cart-service", fallbackFactory = CartClientFallbackFactory.class)
public interface CartClient {

    @PostMapping("/carts/internal/outfit-records/{recordId}")
    void acceptOutfitCart(@PathVariable("recordId") Long recordId);

    @PostMapping("/carts/internal/checkout")
    void checkoutRows(@RequestBody List<OrderDetailDTO> rows);

    @DeleteMapping("/carts")
    void deleteCartItemByIds(@RequestParam("ids") Collection<Long> ids);

    /**
     * 套装批量加购（AI 随心搭推荐后一键加购多件商品）
     */
    @PostMapping("/carts/batch")
    void batchAdd2Cart(@RequestBody CartBatchDTO dto);

    /**
     * 服务间调用：查询指定用户购物车所有 item_id 去重列表
     * 用于 US-AT-17 排除已在购物车中的商品
     */
    @GetMapping("/carts/internal/user/{userId}/item-ids")
    List<Long> queryMyCartItemIds(@PathVariable("userId") Long userId);

    /** Purges one consumer's cart as part of account erasure. */
    @DeleteMapping("/carts/internal/users/{userId}")
    void eraseUserCart(@PathVariable("userId") Long userId);
}
