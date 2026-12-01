package com.hmall.api.config;

import com.hmall.common.utils.UserContext;
import feign.RequestTemplate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class DefaultFeignConfigUserContextTest {
    private final DefaultFeignConfig config = new DefaultFeignConfig();

    @AfterEach
    void clearUser() {
        UserContext.removeUser();
    }

    @Test
    void forwardsCurrentAuthenticatedUser() {
        UserContext.setUser(41L);
        RequestTemplate request = new RequestTemplate();

        config.userInfoRequestInterceptor().apply(request);

        assertEquals("41", request.headers().get("user-info").iterator().next());
    }

    @Test
    void removesUntrustedIdentityHeaderWhenNoUserContextExists() {
        RequestTemplate request = new RequestTemplate();
        request.header("user-info", "999");

        config.userInfoRequestInterceptor().apply(request);

        assertFalse(request.headers().containsKey("user-info"));
    }
}
