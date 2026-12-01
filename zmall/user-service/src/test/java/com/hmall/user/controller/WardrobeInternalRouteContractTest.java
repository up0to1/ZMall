package com.hmall.user.controller;

import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

class WardrobeInternalRouteContractTest {
    @Test
    void serviceOnlyWardrobeReadsAndMutationsUseGatewayBlockedInternalNamespace() throws Exception {
        GetMapping list = WardrobeController.class.getMethod("queryUserWardrobe", Long.class)
                .getAnnotation(GetMapping.class);
        GetMapping items = WardrobeController.class.getMethod("queryWardrobeByIds", List.class)
                .getAnnotation(GetMapping.class);
        DeleteMapping deleteByRecord = WardrobeController.class.getMethod("deleteWardrobeByRecord", Long.class)
                .getAnnotation(DeleteMapping.class);

        assertArrayEquals(new String[]{"/internal/list"}, list.value());
        assertArrayEquals(new String[]{"/internal/items"}, items.value());
        assertArrayEquals(new String[]{"/internal/by-record/{recordId}"}, deleteByRecord.value());
    }
}
