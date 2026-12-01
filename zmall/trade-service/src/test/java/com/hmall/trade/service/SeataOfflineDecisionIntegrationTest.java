package com.hmall.trade.service;

import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import io.seata.core.rpc.netty.TmNettyRemotingClient;
import io.seata.tm.TransactionManagerHolder;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import java.time.Duration;
import static org.junit.jupiter.api.Assertions.*;

/** Run separately, after stopping only mallwork-inventory-tc-test. */
@EnabledIfEnvironmentVariable(named="ZMALL_TEST_SEATA_OFFLINE",matches="true")
class SeataOfflineDecisionIntegrationTest {
    private static JdbcTemplate tc;
    @BeforeAll static void setup() throws Exception { tc=SeataAtTestSupport.initialize(false); }
    @AfterAll static void cleanup() { TmNettyRemotingClient.getInstance().destroy(); }
    @Test void durableProofRemainsUsableWithTheRealCoordinatorOffline() {
        String xid=tc.queryForObject("SELECT xid FROM mallwork_global_decision WHERE decision='COMMITTED' AND application_id='mallwork-at-test' ORDER BY decided_at DESC LIMIT 1",String.class);
        var verifier=new SeataGlobalCommitVerifier(TransactionManagerHolder.get(),new SeataDecisionJournal(tc.getDataSource()));
        assertEquals(CommitState.COMMITTED,verifier.status(xid));
    }
    @Test void noProofAndRealCoordinatorOfflineCannotAuthorizeRecovery() {
        var verifier=new SeataGlobalCommitVerifier(TransactionManagerHolder.get(),new SeataDecisionJournal(tc.getDataSource()));
        assertTimeoutPreemptively(Duration.ofSeconds(15),()->assertEquals(CommitState.UNKNOWN,verifier.status("127.0.0.1:18091:never-recorded")));
    }
}
