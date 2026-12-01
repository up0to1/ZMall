package com.hmall.item.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.hmall.api.dto.AiModelStatsDTO;
import com.hmall.common.utils.UserContext;
import com.hmall.item.domain.po.AiModelImageFeedback;
import com.hmall.item.domain.po.AiTask;
import com.hmall.item.mapper.AiModelImageFeedbackMapper;
import com.hmall.item.mapper.AiTaskMapper;
import com.hmall.item.service.impl.AiStatsServiceImpl;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class AiStatsServiceTest {
    @Test
    void emptySqlAveragesCanBeReturnedAsNullResultRows() {
        MybatisConfiguration config = new MybatisConfiguration();
        MapperBuilderAssistant mappings = new MapperBuilderAssistant(config, "ai-stats-test");
        TableInfoHelper.initTableInfo(mappings, AiTask.class);
        TableInfoHelper.initTableInfo(mappings, AiModelImageFeedback.class);
        AiTaskMapper tasks = mock(AiTaskMapper.class);
        AiModelImageFeedbackMapper feedback = mock(AiModelImageFeedbackMapper.class);
        when(tasks.selectMaps(any())).thenReturn(Collections.singletonList(null));
        when(feedback.selectMaps(any())).thenReturn(Collections.singletonList(null));
        UserContext.setUser(41L);
        try {
            AiModelStatsDTO stats = new AiStatsServiceImpl(tasks, feedback).getOverview();
            assertEquals(0, stats.getTaskTotal());
            assertEquals(0, stats.getAvgCostMs());
            assertEquals(0.0, stats.getAvgRating());
        } finally {
            UserContext.removeUser();
        }
    }
}
