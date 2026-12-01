package com.hmall.api.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;

/** Internal call to remove personal long-term memories stored by the AI outfit service. */
@FeignClient("ai-outfit")
public interface AiOutfitClient {
    @DeleteMapping("/internal/users/{userId}/memory")
    void eraseUserMemory(@PathVariable("userId") Long userId,
                         @RequestHeader("user-info") Long userInfo);
}
