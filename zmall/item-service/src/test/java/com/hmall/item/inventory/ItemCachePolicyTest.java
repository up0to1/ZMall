package com.hmall.item.inventory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.item.cache.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.junit.jupiter.api.Assertions.*;

class ItemCachePolicyTest {
    @Test void skuCacheAndSharedVerifierAreAlwaysRegistered() {
            var source=org.mockito.Mockito.mock(javax.sql.DataSource.class);
            new ApplicationContextRunner().withUserConfiguration(ItemCacheConfiguration.class)
                    .withBean(javax.sql.DataSource.class,()->source)
                    .withBean(org.springframework.jdbc.core.JdbcTemplate.class,()->new org.springframework.jdbc.core.JdbcTemplate(source))
                    .withBean(org.springframework.transaction.PlatformTransactionManager.class,()->new org.springframework.jdbc.datasource.DataSourceTransactionManager(source))
                    .withBean(com.hmall.item.service.IItemService.class,()->org.mockito.Mockito.mock(com.hmall.item.service.IItemService.class))
                    .withBean(org.springframework.data.redis.core.StringRedisTemplate.class,()->org.mockito.Mockito.mock(org.springframework.data.redis.core.StringRedisTemplate.class))
                    .withBean(ObjectMapper.class,ObjectMapper::new)
                    .withBean(io.micrometer.core.instrument.MeterRegistry.class,io.micrometer.core.instrument.simple.SimpleMeterRegistry::new)
                    .run(context->{assertNull(context.getStartupFailure());assertEquals(1,context.getBeansOfType(VersionedItemCache.class).size());
                        assertEquals(1,context.getBeansOfType(ItemCacheInvalidator.class).size());assertEquals(1,context.getBeansOfType(ItemCachePolicy.class).size());
                        assertSame(source,context.getBean(javax.sql.DataSource.class));assertTrue(context.getBeansOfType(ItemCacheJournal.class).isEmpty());});
    }
}
