package com.hmall.trade.service;

import com.hmall.common.connector.GlobalCommitVerifier;
import io.seata.core.model.TransactionManager;
import io.seata.core.model.GlobalStatus;
import io.seata.core.exception.TransactionException;
import io.seata.tm.TransactionManagerHolder;
import org.springframework.stereotype.Component;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;

@Component
public class SeataGlobalCommitVerifier implements GlobalCommitVerifier {
    private final Supplier<TransactionManager> manager;
    private final SeataDecisionJournal journal;
    @Autowired public SeataGlobalCommitVerifier(ObjectProvider<SeataDecisionJournal> journal) {
        this.manager=TransactionManagerHolder::get; this.journal=journal.getIfAvailable();
    }
    public SeataGlobalCommitVerifier(TransactionManager manager) { this(manager,null); }
    public SeataGlobalCommitVerifier(TransactionManager manager,SeataDecisionJournal journal) {
        this.manager=()->manager; this.journal=journal;
    }
    @Override public CommitState status(String xid) {
        if(xid==null) return CommitState.COMMITTED;
        if(xid.isBlank() || xid.length()>128) return CommitState.UNKNOWN;
        if(journal!=null) {
            CommitState proof=journal.status(xid);
            if(proof==CommitState.COMMITTED || proof==CommitState.ROLLED_BACK) return proof;
        }
        try {
            GlobalStatus status=manager.get().getStatus(xid);
            return com.hmall.common.connector.SeataCommitStates.rpc(status==null?null:status.name());
        } catch(TransactionException | RuntimeException error) { return CommitState.UNKNOWN; }
    }
}
