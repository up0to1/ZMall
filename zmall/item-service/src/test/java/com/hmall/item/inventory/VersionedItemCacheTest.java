package com.hmall.item.inventory;

import com.hmall.api.dto.ItemDTO;
import com.hmall.item.cache.VersionedItemCache;
import com.hmall.item.cache.ItemStateUnconfirmedException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real cache decision loop; controllable source/transport boundaries, no Docker or model calls. */
class VersionedItemCacheTest {
    private static ItemDTO product(long id,int price) {var row=new ItemDTO();row.setId(id);row.setPrice(price);return row;}
    private static VersionedItemCache.Head head(String token) {return new VersionedItemCache.Head(token,true,true);}
    private static VersionedItemCache.Snapshot snapshot(String token,int price) {
        return new VersionedItemCache.Snapshot(head(token),product(1,price));
    }
    private static class Source implements VersionedItemCache.Source {
        final AtomicReference<VersionedItemCache.Snapshot> state=new AtomicReference<>(snapshot("v1",1000));
        final AtomicInteger loads=new AtomicInteger();Runnable afterLoad=()->{};
        public VersionedItemCache.Head head(long id) {return state.get().head;}
        public VersionedItemCache.Snapshot load(long id) {loads.incrementAndGet();var result=state.get();afterLoad.run();return result;}
    }
    private static class Backend implements VersionedItemCache.Backend {
        final ConcurrentMap<String,VersionedItemCache.Entry> entries=new ConcurrentHashMap<>();
        boolean failGet,failPut;java.util.function.Consumer<String> beforePut=token->{};
        public VersionedItemCache.Entry get(long id,String token) {
            if(failGet)throw new IllegalStateException("Redis disconnected");return entries.get(id+":"+token);
        }
        public void put(long id,String token,VersionedItemCache.Entry entry) {
            if(failPut)throw new IllegalStateException("Redis disconnected");beforePut.accept(token);entries.put(id+":"+token,entry);
        }
    }
    private final Source source=new Source();private final Backend backend=new Backend();
    private final SimpleMeterRegistry metrics=new SimpleMeterRegistry();
    private VersionedItemCache cache(){return new VersionedItemCache(source,backend,metrics);}

    @Test void hitAvoidsFullReloadButCannotHideNewVersion() {
        var cache=cache();assertEquals(1000,cache.get(1).getPrice());assertEquals(1000,cache.get(1).getPrice());
        assertEquals(1,source.loads.get());source.state.set(snapshot("v2",1200));
        assertEquals(1200,cache.get(1).getPrice());assertEquals(2,source.loads.get());
        assertEquals(1,metrics.get("mallwork.item.cache.events").tag("event","hit").counter().count());
    }
    @Test void pendingHeadBlocksEvenAnExistingConfirmedCache() {
        var cache=cache();cache.get(1);
        source.state.set(new VersionedItemCache.Snapshot(new VersionedItemCache.Head("v2",true,false),product(1,1200)));
        var error=assertThrows(ItemStateUnconfirmedException.class,()->cache.get(1));
        assertEquals(503,error.getStatus().value());assertTrue(error.getReason().contains("ITEM_STATE_UNCONFIRMED"));
        assertEquals(1,source.loads.get());assertFalse(backend.entries.containsKey("1:v2"));
    }
    @Test void pendingSnapshotCannotBePublishedAfterAnInitiallyConfirmedProbe() {
        var dirty=new Source(){@Override public VersionedItemCache.Snapshot load(long id) {
            return new VersionedItemCache.Snapshot(new VersionedItemCache.Head("v2",true,false),product(1,900));
        }};
        assertThrows(ItemStateUnconfirmedException.class,()->new VersionedItemCache(dirty,backend,metrics).get(1));
        assertTrue(backend.entries.isEmpty());
    }
    @Test void versionChangeDuringLoadDiscardsOldBodyAndRetries() {
        source.afterLoad=()->source.state.set(snapshot("v2",1200));
        assertEquals(1200,cache().get(1).getPrice());assertFalse(backend.entries.containsKey("1:v1"));
        assertEquals(1200,backend.entries.get("1:v2").value.getPrice());
    }
    @Test void lateOldFillCannotOverwriteNewVersionOrReturnAsCurrent() throws Exception {
        var reached=new CountDownLatch(1);var release=new CountDownLatch(1);var once=new AtomicBoolean();
        backend.beforePut=token->{if(token.equals("v1")&&once.compareAndSet(false,true)) {
            reached.countDown();try{if(!release.await(10,TimeUnit.SECONDS))throw new IllegalStateException("barrier timeout");}
            catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException(e);}
        }};
        var executor=Executors.newSingleThreadExecutor();var cache=cache();
        try {
            var old=executor.submit(()->cache.get(1));assertTrue(reached.await(10,TimeUnit.SECONDS));
            source.state.set(snapshot("v2",1200));assertEquals(1200,cache.get(1).getPrice());
            release.countDown();assertEquals(1200,old.get(10,TimeUnit.SECONDS).getPrice());
            assertEquals(1200,backend.entries.get("1:v2").value.getPrice());assertEquals(1200,cache.get(1).getPrice());
        }finally{release.countDown();executor.shutdownNow();assertTrue(executor.awaitTermination(10,TimeUnit.SECONDS));}
    }
    @Test void redisFailureFallsBackOnlyToVerifiedSource() {
        backend.failGet=true;backend.failPut=true;var cache=cache();assertEquals(1000,cache.get(1).getPrice());
        source.state.set(new VersionedItemCache.Snapshot(new VersionedItemCache.Head("v2",true,false),product(1,999)));
        assertThrows(ItemStateUnconfirmedException.class,()->cache.get(1));
        assertEquals(1,metrics.get("mallwork.item.cache.events").tag("event","redis_read_failure").counter().count());
        assertEquals(1,metrics.get("mallwork.item.cache.events").tag("event","redis_write_failure").counter().count());
    }
    @Test void wrongProductOrVersionEntryIsNotReturned() {
        for(var entry:new VersionedItemCache.Entry[]{new VersionedItemCache.Entry(2,"v1",product(2,1)),
                new VersionedItemCache.Entry(1,"other",product(1,2)),new VersionedItemCache.Entry(1,"v1",product(2,3))}) {
            backend.entries.put("1:v1",entry);assertEquals(1000,cache().get(1).getPrice());
        }
        assertEquals(3,source.loads.get());
    }
    @Test void sourceFailureIsNotReplacedWithAnOldCacheEntry() {
        var cache=cache();cache.get(1);
        var failed=new Source(){@Override public VersionedItemCache.Head head(long id){throw new IllegalStateException("database unavailable");}};
        assertThrows(IllegalStateException.class,()->new VersionedItemCache(failed,backend,metrics).get(1));
    }
    @Test void inconsistentSourceIdentityIsRejectedInsteadOfCached() {
        source.state.set(new VersionedItemCache.Snapshot(head("v1"),product(2,1)));
        assertThrows(ItemStateUnconfirmedException.class,()->cache().get(1));assertTrue(backend.entries.isEmpty());
    }
    @Test void missingProductDoesNotCreateVersionlessNegativeCache() {
        source.state.set(new VersionedItemCache.Snapshot(new VersionedItemCache.Head(null,false,true),null));
        assertNull(cache().get(1));assertTrue(backend.entries.isEmpty());source.state.set(snapshot("created",1100));
        assertEquals(1100,cache().get(1).getPrice());
    }
    @Test void tombstoneNullBodyIsVersionedAndCannotHideANewLiveVersion() {
        source.state.set(new VersionedItemCache.Snapshot(head("deleted"),null));var cache=cache();
        assertNull(cache.get(1));assertNull(cache.get(1));assertEquals(1,source.loads.get());
        source.state.set(snapshot("new",1300));assertEquals(1300,cache.get(1).getPrice());
    }
    @Test void continuousMutationStopsAfterBoundedAttempts() {
        var unstable=new Source(){int sequence;@Override public VersionedItemCache.Head head(long id){return VersionedItemCacheTest.head("probe-"+(sequence++));}};
        assertThrows(ItemStateUnconfirmedException.class,()->new VersionedItemCache(unstable,backend,metrics).get(1));
        assertEquals(3,unstable.loads.get());assertTrue(backend.entries.isEmpty());
    }
    @Test void existingProductWithoutBaselineFailsClosed() {
        source.state.set(new VersionedItemCache.Snapshot(new VersionedItemCache.Head(null,true,true),product(1,1)));
        assertThrows(ItemStateUnconfirmedException.class,()->cache().get(1));assertTrue(backend.entries.isEmpty());
    }
}
