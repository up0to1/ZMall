package com.hmall.item.cache;

import com.hmall.api.dto.ItemDTO;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Objects;

/** Decision loop only. The Source owns transactional snapshots; Backend owns Redis I/O. */
public final class VersionedItemCache {
    public interface Source {Head head(long itemId);Snapshot load(long itemId);}
    public interface Backend {Entry get(long itemId,String token);void put(long itemId,String token,Entry entry);}
    public static final class Head {
        public final String token;public final boolean exists,confirmed;
        public Head(String token,boolean exists,boolean confirmed){this.token=token;this.exists=exists;this.confirmed=confirmed;}
    }
    public static final class Snapshot {
        public final Head head;public final ItemDTO value;
        public Snapshot(Head head,ItemDTO value){this.head=head;this.value=value;}
    }
    public static final class Entry {
        public final long itemId;public final String token;public final ItemDTO value;
        public Entry(long itemId,String token,ItemDTO value){this.itemId=itemId;this.token=token;this.value=value;}
    }
    private final Source source;private final Backend backend;private final MeterRegistry metrics;
    public VersionedItemCache(Source source,Backend backend,MeterRegistry metrics){
        this.source=Objects.requireNonNull(source);this.backend=Objects.requireNonNull(backend);this.metrics=Objects.requireNonNull(metrics);
    }
    public ItemDTO get(long itemId) {
        if(itemId<=0)throw new IllegalArgumentException("Invalid item ID");
        for(int attempt=0;attempt<3;attempt++) {
            Head head=verified(source.head(itemId));
            if(!head.exists) {
                if(same(head,verified(source.head(itemId))))return null;
                event("version_retry");continue;
            }
            Entry entry=null;
            try{entry=backend.get(itemId,head.token);}catch(RuntimeException unavailable){event("redis_read_failure");}
            if(entry!=null && entry.itemId==itemId && Objects.equals(entry.token,head.token) && validIdentity(itemId,entry.value)) {
                if(same(head,verified(source.head(itemId)))){event("hit");return entry.value;}
                event("version_retry");continue;
            }
            if(entry!=null)event("invalid_entry");
            event("miss");
            Snapshot snapshot=source.load(itemId);
            if(snapshot==null)throw unconfirmed();
            Head loaded=verified(snapshot.head);
            if(!validIdentity(itemId,snapshot.value)||(!loaded.exists && snapshot.value!=null))throw unconfirmed();
            if(!same(loaded,verified(source.head(itemId)))){event("version_retry");continue;}
            if(loaded.exists) {
                try{backend.put(itemId,loaded.token,new Entry(itemId,loaded.token,snapshot.value));}
                catch(RuntimeException unavailable){event("redis_write_failure");}
            }
            // A slow Redis SET may finish after a new transaction; its old key must not become a current response.
            if(same(loaded,verified(source.head(itemId))))return snapshot.value;
            event("version_retry");
        }
        throw unconfirmed();
    }
    private Head verified(Head head) {
        if(head==null||!head.confirmed||(head.exists&&(head.token==null||head.token.isBlank()))
                ||(!head.exists&&head.token!=null))throw unconfirmed();
        return head;
    }
    private boolean same(Head left,Head right){return left.exists==right.exists&&Objects.equals(left.token,right.token);}
    private boolean validIdentity(long itemId,ItemDTO value){return value==null||Long.valueOf(itemId).equals(value.getId());}
    private ItemStateUnconfirmedException unconfirmed(){event("unconfirmed");return new ItemStateUnconfirmedException();}
    private void event(String event){metrics.counter("mallwork.item.cache.events","event",event).increment();}
}
