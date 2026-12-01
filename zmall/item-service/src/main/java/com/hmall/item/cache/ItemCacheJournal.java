package com.hmall.item.cache;

public final class ItemCacheJournal {
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final com.zaxxer.hikari.HikariDataSource pool;
    public ItemCacheJournal(javax.sql.DataSource source) {pool=null;jdbc=new org.springframework.jdbc.core.JdbcTemplate(source);jdbc.setQueryTimeout(2);}
    public ItemCacheJournal(String url,String username,String password) {
        if(url==null||!url.startsWith("jdbc:mysql://")||username==null||username.isBlank()||password==null||password.isBlank())
            throw new IllegalArgumentException("Explicit MySQL journal credentials required");
        var config=new com.zaxxer.hikari.HikariConfig();config.setJdbcUrl(url);config.setUsername(username);config.setPassword(password);
        config.setPoolName("item-cache-tc-journal-readonly");config.setReadOnly(true);config.setMaximumPoolSize(2);config.setMinimumIdle(0);
        config.setConnectionTimeout(3000);config.setInitializationFailTimeout(-1);
        config.addDataSourceProperty("connectTimeout","3000");config.addDataSourceProperty("socketTimeout","3000");
        pool=new com.zaxxer.hikari.HikariDataSource(config);jdbc=new org.springframework.jdbc.core.JdbcTemplate(pool);jdbc.setQueryTimeout(2);
    }
    public com.hmall.common.connector.GlobalCommitVerifier.CommitState status(String xid){
        var unknown=com.hmall.common.connector.GlobalCommitVerifier.CommitState.UNKNOWN;
        if(xid==null||xid.isBlank()||xid.length()>128)return unknown;
        try {
            var rows=jdbc.query("SELECT decision,seata_status FROM mallwork_global_decision WHERE xid=?",
                    (row,n)->com.hmall.common.connector.SeataCommitStates.journal(row.getString(1),row.getInt(2)),xid);
            return rows.size()==1?rows.get(0):unknown;
        }catch(org.springframework.dao.DataAccessException unavailable){return unknown;}
    }
    @javax.annotation.PreDestroy public void close(){if(pool!=null)pool.close();}
}
