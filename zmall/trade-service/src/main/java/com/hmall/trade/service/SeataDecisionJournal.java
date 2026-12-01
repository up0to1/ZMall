package com.hmall.trade.service;

import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import javax.annotation.PreDestroy;
import javax.sql.DataSource;
import java.util.List;

/** Dedicated SELECT-only TC journal connection, never an application DataSource bean. */
@Component
@ConditionalOnProperty(prefix="mallwork.inventory.seata-journal",name="enabled",havingValue="true")
public class SeataDecisionJournal {
    private final JdbcTemplate journal;
    private final HikariDataSource ownedPool;

    @Autowired
    public SeataDecisionJournal(@Value("${mallwork.inventory.seata-journal.url}") String url,
            @Value("${mallwork.inventory.seata-journal.username}") String username,
            @Value("${mallwork.inventory.seata-journal.password}") String password) {
        if(!url.startsWith("jdbc:mysql://") || username.isBlank() || password.isBlank())
            throw new IllegalArgumentException("Explicit MySQL journal credentials required");
        HikariConfig config=new HikariConfig();
        config.setJdbcUrl(url); config.setUsername(username); config.setPassword(password);
        config.setPoolName("inventory-tc-journal-readonly"); config.setReadOnly(true);
        config.setMaximumPoolSize(2); config.setMinimumIdle(0); config.setConnectionTimeout(3000);
        config.setInitializationFailTimeout(-1);
        config.addDataSourceProperty("connectTimeout","3000"); config.addDataSourceProperty("socketTimeout","3000");
        ownedPool=new HikariDataSource(config); journal=new JdbcTemplate(ownedPool); journal.setQueryTimeout(2);
    }
    SeataDecisionJournal(DataSource source) { ownedPool=null; journal=new JdbcTemplate(source); journal.setQueryTimeout(2); }

    boolean isReadable() {
        try {
            journal.queryForList("SELECT xid FROM mallwork_global_decision LIMIT 0");
            return true;
        } catch (DataAccessException unavailable) {
            return false;
        }
    }

    public CommitState status(String xid) {
        if(xid==null || xid.isBlank() || xid.length()>128) return CommitState.UNKNOWN;
        try {
            List<CommitState> rows=journal.query("SELECT decision,seata_status FROM mallwork_global_decision WHERE xid=? "
                    + "AND ((decision='COMMITTED' AND seata_status IN (8,9)) OR (decision='ROLLED_BACK' AND seata_status IN (11,13)))",
                    (row,index)->com.hmall.common.connector.SeataCommitStates.journal(row.getString(1),row.getInt(2)),xid);
            return rows.size()==1 ? rows.get(0) : CommitState.UNKNOWN;
        } catch(DataAccessException | IllegalArgumentException unavailable) {
            return CommitState.UNKNOWN;
        }
    }
    @PreDestroy public void close() { if(ownedPool!=null) ownedPool.close(); }
}
