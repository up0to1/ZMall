package com.hmall.item.inventory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.api.dto.ItemDTO;
import com.hmall.item.cache.*;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.time.Duration;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class RedisItemCacheTest {
    private LettuceConnectionFactory connection;private StringRedisTemplate redis;private RedisItemCacheBackend backend;
    private final List<String> owned=new ArrayList<>();private final long item=9000001;
    @BeforeEach void setup() {
        String port=System.getenv("ZMALL_TEST_REDIS_PORT");
        if(port==null||!port.matches("[0-9]{1,5}"))throw new IllegalStateException("Dedicated Redis test port required");
        connection=new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1",Integer.parseInt(port)));
        connection.afterPropertiesSet();redis=new StringRedisTemplate(connection);
        backend=new RedisItemCacheBackend(redis,new ObjectMapper().findAndRegisterModules());
    }
    @AfterEach void cleanup(){try{if(redis!=null&&!owned.isEmpty())redis.delete(owned);}finally{if(connection!=null)connection.destroy();}}
    private String token(){return UUID.randomUUID().toString();}
    private String key(String token){String key="cache:item:v2:"+item+":"+token;owned.add(key);return key;}
    @Test void bodyAndTombstoneRoundTripInVersionSpecificKeys() {
        String first=token(),second=token();key(first);key(second);var itemDto=new ItemDTO();itemDto.setId(item);itemDto.setPrice(1200);
        backend.put(item,first,new VersionedItemCache.Entry(item,first,itemDto));backend.put(item,second,new VersionedItemCache.Entry(item,second,null));
        assertNotNull(backend.get(item,first));assertEquals(1200,backend.get(item,first).value.getPrice());assertNull(backend.get(item,second).value);
        assertTrue(redis.getExpire(key(first))>0);assertTrue(redis.getExpire(key(first))<=1800);
    }
    @Test void invalidationDeletesOnlyTheOldVersionAndExactLegacyKey() {
        String first=token(),second=token();String oldKey=key(first),newKey=key(second),legacy="cache:item:"+item;owned.add(legacy);
        redis.opsForValue().set(oldKey,"old",Duration.ofMinutes(5));redis.opsForValue().set(newKey,"new",Duration.ofMinutes(5));
        redis.opsForValue().set(legacy,"legacy",Duration.ofMinutes(5));backend.invalidate(item,first);backend.invalidate(item,first);
        assertNull(redis.opsForValue().get(oldKey));assertNull(redis.opsForValue().get(legacy));assertEquals("new",redis.opsForValue().get(newKey));
    }
    @Test void malformedEntryCannotBecomeACachedTombstone() {
        String token=token();redis.opsForValue().set(key(token),"{\"itemId\":9000001,\"token\":\""+token+"\"}",Duration.ofMinutes(5));
        assertThrows(RuntimeException.class,()->backend.get(item,token));
    }
}
