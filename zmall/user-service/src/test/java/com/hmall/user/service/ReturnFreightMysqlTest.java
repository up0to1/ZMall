package com.hmall.user.service;

import com.hmall.user.mapper.UserBalanceLedgerMapper;
import com.hmall.user.mapper.UserMapper;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ReturnFreightMysqlTest {
    @Test
    void onlyOnceAfterConfirmationFullReceiptAndGlobalCommit() throws Exception {
        assumeTrue("ephemeral".equals(System.getenv("ZMALL_FREIGHT_FIXTURE")));
        var ds = new DriverManagerDataSource("jdbc:mysql://127.0.0.1:33077/hm-user?useSSL=false&allowPublicKeyRetrieval=true",
                "root", System.getenv("ZMALL_TEST_MYSQL_PASSWORD"));
        var jdbc = new JdbcTemplate(ds);
        var bean = new SqlSessionFactoryBean();
        bean.setDataSource(ds);
        var factory = bean.getObject();
        factory.getConfiguration().addMapper(UserMapper.class);
        factory.getConfiguration().addMapper(UserBalanceLedgerMapper.class);
        var sql = new SqlSessionTemplate(factory);
        var task = new ReturnFreightSettlement(jdbc, sql.getMapper(UserMapper.class),
                sql.getMapper(UserBalanceLedgerMapper.class), new DataSourceTransactionManager(ds));
        jdbc.update("INSERT INTO user(id,username,password,balance,role,create_time,update_time) VALUES "
                + "(99101,'fixture-buyer','disabled',20,1,NOW(),NOW()),(99102,'fixture-seller','disabled',99,2,NOW(),NOW())");
        jdbc.update("INSERT INTO `hm-social`.shop(id,user_id,shop_name) VALUES (99103,99102,'fixture-shop')");
        jdbc.update("INSERT INTO `hm-trade`.`order`(id,user_id,payment_type) VALUES(99104,99101,3)");
        jdbc.update("INSERT INTO `hm-trade`.order_return_case(id,order_id,package_id,buyer_id,merchant_id,request_key,reason,status,carrier,tracking_number) "
                + "VALUES(99105,99104,99106,99101,99103,'case','test','PARTIALLY_RECEIVED','express','T01')");
        jdbc.update("INSERT INTO `hm-trade`.order_return_freight(case_id,waybill_hash,amount_minor,state,confirmed_by) "
                + "VALUES(99105,SHA2(JSON_ARRAY('express','T01'),256),100,'APPROVED',99102)");
        String state = "SELECT state FROM `hm-trade`.order_return_freight WHERE case_id=99105";
        String receipt = "INSERT INTO `hm-trade`.order_return_case_receipt(id,order_id,package_id,case_id,merchant_id,request_key,case_version,payment_ledger_id,goods_minor,freight_minor,state,global_xid,settled_at) "
                + "VALUES(?,99104,99106,99105,99103,?,1,10,100,0,'SETTLED',?,NOW())";
        String evidence = "INSERT INTO `hm-trade`.order_return_case_inventory(receipt_id,state,reason_code) VALUES(?,'NEEDS_REVIEW','LEGACY')";
        jdbc.update(receipt,99107,"first","xid-1");
        jdbc.update(evidence,99107);
        task.settlePending();
        assertEquals("APPROVED",jdbc.queryForObject(state,String.class));
        jdbc.update(receipt,99108,"second","xid-2");
        jdbc.update("UPDATE `hm-trade`.order_return_case SET status='COMPLETED' WHERE id=99105");
        task.settlePending();
        assertEquals("APPROVED",jdbc.queryForObject(state,String.class));
        jdbc.update(evidence,99108);
        task.settlePending();
        assertEquals("INSUFFICIENT",jdbc.queryForObject(state,String.class));
        jdbc.update("UPDATE user SET balance=150 WHERE id=99102");
        task.settlePending();
        task.settlePending();
        assertEquals("PAID",jdbc.queryForObject(state,String.class));
        assertEquals(50,jdbc.queryForObject("SELECT balance FROM user WHERE id=99102",Integer.class));
        assertEquals(120,jdbc.queryForObject("SELECT balance FROM user WHERE id=99101",Integer.class));
        assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM user_balance_ledger WHERE correlation_id='return-freight:99105'",Integer.class));
        assertEquals(0,jdbc.queryForObject("SELECT SUM(delta) FROM user_balance_ledger WHERE correlation_id='return-freight:99105'",Integer.class));
    }
}
