package com.hmall.item.inventory;

import com.hmall.api.dto.InventoryCommandDTO;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.common.utils.UserContext;
import com.hmall.item.controller.LegacyReturnReceiptController;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LegacyReturnReceiptTest {
    final JdbcTemplate jdbc=mock(JdbcTemplate.class);
    final InventoryCommandService inventory=mock(InventoryCommandService.class);
    final LegacyReturnReceiptController controller=new LegacyReturnReceiptController(jdbc,inventory);
    final LegacyReturnReceiptController.Batch batch=new LegacyReturnReceiptController.Batch();
    @BeforeEach void prepare(){
        UserContext.setUser(7L);
        batch.setSkuId(100L);batch.setQuantity(3);batch.setPreviouslyReceived(0);
        when(jdbc.queryForList(contains("shop_governance"),eq(String.class),eq(7L))).thenReturn(List.of("FROZEN"));
        when(jdbc.queryForList(contains("order_detail_id"),eq(11L),eq(7L))).thenReturn(List.of(Map.of("item_id",1L,"order_detail_id",10L,"quantity",5)));
        when(jdbc.queryForObject(contains("SUM(m.delta)"),eq(Long.class),eq(11L))).thenReturn(0L);
    }
    @AfterEach void resetActor(){UserContext.removeUser();}
    @Test void merchantCannotCloseEvenTheirOwnCase(){
        assertThrows(ForbiddenException.class,()->controller.close(11L,null,null));
        verifyNoInteractions(inventory);
    }
    @Test void anotherMerchantCannotAddAnExplanation(){
        assertThrows(BadRequestException.class,()->controller.explain(12L,new LegacyReturnReceiptController.Explanation()));
        verifyNoInteractions(inventory);
    }
    @Test void forgedPlatformHeaderWithoutActiveDatabaseRoleCannotClose(){
        assertThrows(ForbiddenException.class,()->controller.close(11L,null,com.hmall.common.enums.UserRole.PLATFORM_ADMIN));
        verifyNoInteractions(inventory);
    }
    @Test void closingRequiresAnExplanationForThisReleaseByItsMerchant(){
        when(jdbc.queryForList(contains("status=1 FOR SHARE"),eq(Long.class),eq(7L),eq(3))).thenReturn(List.of(7L));
        when(jdbc.queryForList(contains("SELECT merchant_id,quantity"),eq(11L)))
                .thenReturn(List.of(Map.of("merchant_id",9L,"quantity",5)));
        var explanation=new LegacyReturnReceiptController.Explanation();
        explanation.setReason("盘点完成");
        assertThrows(BadRequestException.class,()->controller.close(11L,explanation,3));
        verify(jdbc,never()).update(contains("INSERT INTO"),any(),any(),any(),any());
        verifyNoInteractions(inventory);
    }
    @Test void closingRemainingUnitsWritesOnlyAnAuditEvent(){
        when(jdbc.queryForList(contains("status=1 FOR SHARE"),eq(Long.class),eq(7L),eq(3))).thenReturn(List.of(7L));
        when(jdbc.queryForList(contains("action='LEGACY_RETURN_NOTE'"),eq(Long.class),eq(9L),eq(9L),eq("11:%")))
                .thenReturn(List.of(99L));
        when(jdbc.queryForList(contains("SELECT merchant_id,quantity"),eq(11L)))
                .thenReturn(List.of(Map.of("merchant_id",9L,"quantity",5)));
        when(jdbc.queryForObject(contains("SUM(m.delta)"),eq(Long.class),eq(11L))).thenReturn(2L);
        var explanation=new LegacyReturnReceiptController.Explanation();
        explanation.setReason("无法核实规格");
        controller.close(11L,explanation,com.hmall.common.enums.UserRole.PLATFORM_ADMIN);
        verify(jdbc).update(contains("merchant_governance_audit"),eq(7L),eq(9L),eq("LEGACY_NO_RESTOCK"),eq("11:不回补 3 件；无法核实规格"));
        verifyNoInteractions(inventory);
    }
    @Test void evidenceHoldCanOnlyCloseAfterOwnerNoteAndCannotCallInventory(){
        when(jdbc.queryForList(contains("status=1 FOR SHARE"),eq(Long.class),eq(7L),eq(3))).thenReturn(List.of(7L));
        when(jdbc.queryForList(contains("status=5 FOR UPDATE"),eq(Long.class),eq(11L))).thenReturn(List.of(9L));
        when(jdbc.queryForList(contains("SELECT p.id"),eq(Long.class),eq(11L))).thenReturn(List.of(11L));
        var reason=new LegacyReturnReceiptController.Explanation();
        reason.setReason("核对后无实物");
        assertThrows(BadRequestException.class,()->controller.closePackage(11L,reason,3));
        when(jdbc.queryForList(contains("action='SKU_REFUND_NOTE'"),eq(Long.class),eq(9L),eq(9L),eq("package:11:%"))).thenReturn(List.of(12L));
        controller.closePackage(11L,reason,3);
        verify(jdbc).update(contains("merchant_governance_audit"),eq(7L),eq(9L),eq("SKU_REFUND_CLOSED"),eq("package:11:核对后无实物"));
        verifyNoInteractions(inventory);
    }
    @Test void closedRemainderCannotReceive(){
        when(jdbc.queryForList(contains("reason LIKE ?"),eq(Long.class),eq("11:%"))).thenReturn(List.of(1L));
        assertThrows(BadRequestException.class,()->controller.receive(11L,batch));
        verifyNoInteractions(inventory);
    }
    @Test void frozenStoreMayReceiveOnlyVerifiedUnits(){
        controller.receive(11L,batch);
        verify(inventory).execute(argThat(c -> c.getMerchantId()==7L && c.getOperationKey().equals("LEGACY_RETURN:11:0")
                && c.getLines().get(0).getNum()==3 && c.getLines().get(0).getItemId()==1L));
    }
    @Test void excessOrStaleQuantityCannotWrite(){
        batch.setQuantity(6);
        assertThrows(BadRequestException.class,()->controller.receive(11L,batch));
        batch.setQuantity(2);batch.setPreviouslyReceived(3);
        assertThrows(BadRequestException.class,()->controller.receive(11L,batch));
        verifyNoInteractions(inventory);
    }
    @Test void deletedStoreCannotRecordHistoricalInventory(){
        when(jdbc.queryForList(contains("shop_governance"),eq(String.class),eq(7L))).thenReturn(List.of("DELETED"));
        assertThrows(ForbiddenException.class,()->controller.receive(11L,batch));
        verifyNoInteractions(inventory);
    }
}
