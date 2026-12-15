package com.hmall.trade.service;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.HashMap;
import com.hmall.trade.domain.po.Order;
import com.hmall.common.exception.ForbiddenException;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class CommerceReadMysqlTest {
    @Test
    void caseOwnerAcceptsExactWaybillAndComplaintCanCloseAfterEvidence() {
        assumeTrue("ephemeral".equals(System.getenv("ZMALL_FREIGHT_FIXTURE")));
        var ds = new DriverManagerDataSource("jdbc:mysql://127.0.0.1:33077/hm-trade?useSSL=false&allowPublicKeyRetrieval=true",
                "root", System.getenv("ZMALL_TEST_MYSQL_PASSWORD"));
        var jdbc = new JdbcTemplate(ds);
        new TransactionTemplate(new DataSourceTransactionManager(ds)).executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            jdbc.update("INSERT INTO `hm-user`.user(id,username,password,role,status,create_time,update_time) "
                    + "VALUES (99202,'fixture-owner','disabled',2,1,NOW(),NOW())");
            jdbc.update("INSERT INTO `hm-social`.shop(id,user_id,shop_name) VALUES (99203,99202,'fixture-store')");
            jdbc.update("INSERT INTO `order`(id,user_id,payment_type) VALUES(99204,99201,3)");
            jdbc.update("INSERT INTO order_store_package(id,order_id,merchant_id,status,paid_amount) VALUES(99206,99204,99203,3,1000)");
            jdbc.update("INSERT INTO order_return_case(id,order_id,package_id,buyer_id,merchant_id,request_key,reason,status,carrier,tracking_number) "
                    + "VALUES(99205,99204,99206,99201,99203,'case','test','AWAITING_RECEIPT','express','T01')");
            var orders = mock(StorePackageService.class);
            var order = new Order();
            order.setUserId(99201L);
            var target = new StorePackageService.ReturnPackage(order,99206,99203,3,1000,0);
            when(orders.returnPackage(eq(99204L),eq(99206L),anyBoolean(),anyBoolean())).thenReturn(target);
            var freight = new ReturnFreightService(jdbc,orders);
            assertEquals("REQUESTED", freight.submit(99204,99206,99205,1,500,null,null).get("state"));
            assertThrows(ForbiddenException.class, () -> freight.submit(99204,99206,99205,1,500,true,99207L));
            assertEquals("APPROVED", freight.submit(99204,99206,99205,1,500,true,99202L).get("state"));
            jdbc.update("UPDATE order_return_case SET tracking_number='T02' WHERE id=99205");
            assertEquals("NONE", freight.read(99204,99206,99205,false).get("state"));
            jdbc.update("INSERT INTO order_dispute(id,package_id,buyer_id,kind,description) VALUES(99208,99206,99201,'complaint','test')");
            var service = new ComplaintService(jdbc);
            service.handle(99208,99209,"ACCEPT",0,"受理");
            service.handle(99208,99209,"ASK_BUYER",1,"请补证");
            service.respond(99204,99206,99208,99201,false,2,"已提交");
            service.handle(99208,99209,"ASK_MERCHANT",3,"请说明");
            service.respond(99204,99206,99208,99203,true,4,"已回复");
            service.handle(99208,99209,"MEDIATE",5,"达成一致");
            service.handle(99208,99209,"CLOSE",6,"结案");
            var rows = (java.util.List<?>)service.page(99204L,99203L,"complaint","CLOSED",1).get("rows");
            assertEquals(1,rows.size());
            var audit = new OperationAuditService(jdbc).page(99204L,99203L,null,"COMPLAINT",1);
            assertEquals(7,((java.util.List<?>)audit.get("rows")).size());
        });
    }

    @Test
    void projectsAuditComplaintAndFunnelFromMigratedSchemas() {
        assumeTrue("ephemeral".equals(System.getenv("ZMALL_FREIGHT_FIXTURE")));
        var ds = new DriverManagerDataSource("jdbc:mysql://127.0.0.1:33077/hm-trade?useSSL=false&allowPublicKeyRetrieval=true",
                "root", System.getenv("ZMALL_TEST_MYSQL_PASSWORD"));
        var jdbc = new JdbcTemplate(ds);
        var result = new HashMap<String,Object>();
        ShopConversionMetrics.append(jdbc, 99103, result);
        assertTrue(result.keySet().containsAll(java.util.List.of("funnel", "paidUnits", "returnedUnits")));
        assertTrue(new OperationAuditService(jdbc).page(null,null,null,null,1).containsKey("rows"));
        assertTrue(new ComplaintService(jdbc).page(null,null,null,null,1).containsKey("rows"));
    }
}
