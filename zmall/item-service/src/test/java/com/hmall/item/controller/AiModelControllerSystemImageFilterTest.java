package com.hmall.item.controller;

import com.hmall.common.domain.PageQuery;
import com.hmall.common.utils.UserContext;
import com.hmall.item.service.IAiTaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class AiModelControllerSystemImageFilterTest {
    private final IAiTaskService aiTaskService = mock(IAiTaskService.class);
    private final AiModelController controller = new AiModelController(aiTaskService);

    @AfterEach
    void clearUserContext() {
        UserContext.removeUser();
    }

    @Test
    void forwardsMineOnlyFilterAndAuthenticatedUserToThePagedQuery() {
        PageQuery pageQuery = new PageQuery();
        UserContext.setUser(42L);

        controller.listSystemImages("female", "wheat", true, pageQuery);

        verify(aiTaskService).listSystemModelImages("female", "wheat", true, 42L, pageQuery);
    }
}
