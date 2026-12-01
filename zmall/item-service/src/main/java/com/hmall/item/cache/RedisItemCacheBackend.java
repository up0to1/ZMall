package com.hmall.item.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.redis.core.StringRedisTemplate;
import com.hmall.api.dto.ItemDTO;
import java.util.*;
import java.util.concurrent.TimeUnit;

public final class RedisItemCacheBackend implements VersionedItemCache.Backend {
    private static final String COUNTER="monitor:hot:cache:item:";
    private final StringRedisTemplate redis;private final ObjectMapper json;
    public RedisItemCacheBackend(StringRedisTemplate redis,ObjectMapper json) {this.redis=redis;this.json=json;}
    public void recordAccess(long id){redis.opsForZSet().incrementScore(COUNTER,Long.toString(id),1);}
    public VersionedItemCache.Entry get(long id,String token){
        String text=redis.opsForValue().get(key(id,token));if(text==null)return null;
        try {
            var node=json.readTree(text);
            if(node==null||!node.isObject()||!node.hasNonNull("itemId")||!node.hasNonNull("token")||!node.get("token").isTextual()
                    ||!node.has("value"))throw new IllegalArgumentException("Malformed item cache entry");
            var idNode=node.get("itemId");
            if(!(idNode.isIntegralNumber()&&idNode.canConvertToLong())&&!(idNode.isTextual()&&idNode.textValue().matches("[0-9]{1,19}")))
                throw new IllegalArgumentException("Malformed cached identity");
            long cachedId=Long.parseLong(idNode.asText());
            ItemDTO value=node.get("value").isNull()?null:json.treeToValue(node.get("value"),ItemDTO.class);
            return new VersionedItemCache.Entry(cachedId,node.get("token").textValue(),value);
        }catch(java.io.IOException error){throw new IllegalStateException("Invalid cached snapshot",error);}
    }
    public void put(long id,String token,VersionedItemCache.Entry entry) {
        try {
            Double score=redis.opsForZSet().score(COUNTER,Long.toString(id));
            redis.opsForValue().set(key(id,token),json.writeValueAsString(entry),score!=null&&score>=50?30:5,TimeUnit.MINUTES);
        }catch(com.fasterxml.jackson.core.JsonProcessingException error){throw new IllegalStateException("Cannot encode item cache",error);}
    }
    public void invalidate(long id,String token) {
        List<String> keys=new ArrayList<>();keys.add("cache:item:"+id);
        if(token!=null)keys.add(key(id,token));
        redis.delete(keys);
    }
    private String key(long id,String token){
        if(id<=0||token==null||!token.matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"))
            throw new IllegalArgumentException("Invalid item cache identity");
        return "cache:item:v2:"+id+":"+token;
    }
}
