package com.hmall.common.connector;

/** Positive terminal proof only; missing/retired transaction state is never assumed committed. */
@FunctionalInterface
public interface GlobalCommitVerifier {
    enum CommitState { COMMITTED, ROLLED_BACK, PENDING, UNKNOWN }
    CommitState status(String xid);
    default boolean committed(String xid) { return status(xid)==CommitState.COMMITTED; }
}
