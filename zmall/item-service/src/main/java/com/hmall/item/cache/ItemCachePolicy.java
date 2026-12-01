package com.hmall.item.cache;

import com.hmall.common.hotkey.*;
import org.aspectj.lang.ProceedingJoinPoint;
import org.springframework.jdbc.core.JdbcTemplate;
import io.micrometer.core.instrument.MeterRegistry;

public final class ItemCachePolicy implements HotKeyCachePolicy {
    private final JdbcTemplate jdbc;private final VersionedItemCache cache;
    private final RedisItemCacheBackend backend;private final MeterRegistry metrics;
    public ItemCachePolicy(JdbcTemplate jdbc,VersionedItemCache cache,RedisItemCacheBackend backend,MeterRegistry metrics) {
        this.jdbc=jdbc;this.cache=cache;this.backend=backend;this.metrics=metrics;
    }
    public boolean supports(ProceedingJoinPoint call,HotKeyCache annotation){
        if(!(call.getTarget() instanceof com.hmall.item.controller.ItemController)
                || !call.getSignature().getName().equals("queryItemById") || !"cache:item:".equals(annotation.prefix()))return false;
        long id=id(call);
        try {
            var types=jdbc.query("SELECT CAST(item_type AS SIGNED) FROM item WHERE id=?",(row,n)->row.getInt(1),id);
            return types.isEmpty() || types.get(0)!=2;
        }catch(org.springframework.dao.DataAccessException unavailable){throw new ItemStateUnconfirmedException();}
    }
    public Object read(ProceedingJoinPoint call,HotKeyCache annotation){
        long id=id(call);
        try{backend.recordAccess(id);}catch(RuntimeException unavailable){metrics.counter("mallwork.item.cache.events","event","redis_counter_failure").increment();}
        return cache.get(id);
    }
    private long id(ProceedingJoinPoint call){
        Object[] args=call.getArgs();
        if(args.length!=1 || !(args[0] instanceof Long) || (Long)args[0]<=0)throw new IllegalArgumentException("Invalid item id");
        return (Long)args[0];
    }
}
