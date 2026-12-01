package com.hmall.item.cache;

import org.springframework.context.annotation.Configuration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.data.redis.core.StringRedisTemplate;
import com.hmall.item.service.IItemService;
import com.hmall.common.connector.GlobalCommitVerifier;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;

@Configuration
public class ItemCacheConfiguration {
    @Bean @ConditionalOnProperty(prefix="mallwork.inventory.seata-journal",name="enabled",havingValue="true")
    ItemCacheJournal itemCacheJournal(@Value("${mallwork.inventory.seata-journal.url}")String url,
            @Value("${mallwork.inventory.seata-journal.username}")String user,@Value("${mallwork.inventory.seata-journal.password}")String password){
        return new ItemCacheJournal(url,user,password);
    }
    @Bean ItemCacheCommitVerifier itemCacheCommitVerifier(ObjectProvider<ItemCacheJournal> journal){
        return new ItemCacheCommitVerifier(io.seata.tm.TransactionManagerHolder::get,xid->{
            var configured=journal.getIfAvailable();return configured==null?GlobalCommitVerifier.CommitState.UNKNOWN:configured.status(xid);
        });
    }
    @Bean ItemCacheSource itemCacheSource(JdbcTemplate jdbc,PlatformTransactionManager manager,IItemService items,ItemCacheCommitVerifier verifier){
        return new ItemCacheSource(jdbc,manager,items,verifier);
    }
    @Bean RedisItemCacheBackend redisItemCacheBackend(StringRedisTemplate redis,ObjectMapper json){return new RedisItemCacheBackend(redis,json);}
    @Bean VersionedItemCache versionedItemCache(ItemCacheSource source,RedisItemCacheBackend backend,MeterRegistry metrics){return new VersionedItemCache(source,backend,metrics);}
    @Bean ItemCachePolicy itemCachePolicy(JdbcTemplate jdbc,VersionedItemCache cache,RedisItemCacheBackend backend,MeterRegistry metrics){return new ItemCachePolicy(jdbc,cache,backend,metrics);}
    @Bean ItemCacheInvalidator itemCacheInvalidator(JdbcTemplate jdbc,PlatformTransactionManager manager,ItemCacheCommitVerifier verifier,RedisItemCacheBackend backend,MeterRegistry metrics){
        return new ItemCacheInvalidator(jdbc,manager,verifier,backend::invalidate,metrics);
    }
    @Bean InvalidationSchedule itemCacheInvalidationSchedule(ItemCacheInvalidator worker,MeterRegistry metrics){return new InvalidationSchedule(worker,metrics);}
    static final class InvalidationSchedule {
        private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(InvalidationSchedule.class);
        private final ItemCacheInvalidator worker;private final MeterRegistry metrics;
        InvalidationSchedule(ItemCacheInvalidator worker,MeterRegistry metrics){this.worker=worker;this.metrics=metrics;}
        @org.springframework.scheduling.annotation.Scheduled(fixedDelayString="${mallwork.inventory.cache-invalidation-delay-ms:1000}")
        public void deliver(){
            try{worker.runBatch(100);}catch(RuntimeException unavailable){
                metrics.counter("mallwork.item.cache.invalidation.events","event","batch_failure").increment();
                LOG.warn("Item cache invalidation batch unavailable; durable events remain pending ({})",unavailable.getClass().getSimpleName());
            }
        }
    }
}
