package com.hmall.item.cache;

import com.hmall.common.connector.GlobalCommitVerifier;
import com.hmall.common.connector.SeataCommitStates;
import io.seata.core.model.TransactionManager;
import java.util.function.*;

public final class ItemCacheCommitVerifier implements GlobalCommitVerifier {
    private final Supplier<TransactionManager> manager;private final Function<String,CommitState> journal;
    public ItemCacheCommitVerifier(Supplier<TransactionManager> manager,Function<String,CommitState> journal) {
        this.manager=manager;this.journal=journal;
    }
    public CommitState status(String xid){
        if(xid==null)return CommitState.COMMITTED;
        if(xid.isBlank()||xid.length()>128)return CommitState.UNKNOWN;
        try {
            CommitState proof=journal.apply(xid);
            if(proof==CommitState.COMMITTED||proof==CommitState.ROLLED_BACK)return proof;
        }catch(RuntimeException unavailable){/* RPC remains conservative if the journal is unavailable. */}
        try {
            var status=manager.get().getStatus(xid);
            return SeataCommitStates.rpc(status==null?null:status.name());
        }catch(io.seata.core.exception.TransactionException|RuntimeException unavailable){return CommitState.UNKNOWN;}
    }
}
