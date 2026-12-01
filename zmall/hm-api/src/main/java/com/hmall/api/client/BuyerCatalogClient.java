package com.hmall.api.client;

import com.hmall.api.dto.ItemDTO;
import com.hmall.common.domain.PageDTO;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

@FeignClient(value="item-service",contextId="mallworkPublicCatalog")
public interface BuyerCatalogClient {
    @GetMapping("/search/list?pageNo=1&pageSize=12")
    PageDTO<ItemDTO> search(@RequestParam("key") String keyword);
}
