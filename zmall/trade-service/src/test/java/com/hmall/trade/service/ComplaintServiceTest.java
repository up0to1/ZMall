package com.hmall.trade.service;

import com.hmall.common.exception.BadRequestException;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.common.utils.UserContext;
import com.hmall.trade.controller.OrderSupportController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ComplaintServiceTest {
    @AfterEach void clearUser() { UserContext.removeUser(); }

    @Test void onlyRequestedPartyReleasesWaitAndOnlyADecisionCanClose() {
        assertEquals("REVIEW",ComplaintService.transition("OPEN","ACCEPT"));
        assertEquals("WAIT_MERCHANT",ComplaintService.transition("REVIEW","ASK_MERCHANT"));
        assertEquals("WAIT_MERCHANT",ComplaintService.transition("WAIT_MERCHANT","EVIDENCE"));
        assertEquals("REVIEW",ComplaintService.transition("WAIT_MERCHANT","REPLY"));
        assertEquals("WAIT_BUYER",ComplaintService.transition("REVIEW","ASK_BUYER"));
        assertEquals("WAIT_BUYER",ComplaintService.transition("WAIT_BUYER","REPLY"));
        assertEquals("REVIEW",ComplaintService.transition("WAIT_BUYER","EVIDENCE"));
        for (String decision:List.of("UPHOLD","DISMISS","MEDIATE")) {
            assertEquals("DECIDED",ComplaintService.transition("REVIEW",decision));
            assertThrows(CheckoutException.class,()->ComplaintService.transition("OPEN",decision));
        }
        assertEquals("CLOSED",ComplaintService.transition("DECIDED","CLOSE"));
        assertThrows(CheckoutException.class,()->ComplaintService.transition("REVIEW","CLOSE"));
        assertThrows(CheckoutException.class,()->ComplaintService.transition("DECIDED","EVIDENCE"));
        assertThrows(CheckoutException.class,()->ComplaintService.transition("CLOSED","REPLY"));
    }

    @Test void unrelatedMerchantAndDeletedBuyerCannotAppend() {
        var jdbc=mock(JdbcTemplate.class);
        var service=new ComplaintService(jdbc);
        assertThrows(ForbiddenException.class,()->service.respond(1,2,3,4,true,0,"说明"));
        assertThrows(ForbiddenException.class,()->service.respond(1,2,3,4,false,0,"凭证"));
        verify(jdbc).queryForList(contains("p.merchant_id=?"),eq(Long.class),eq(3L),eq(1L),eq(2L),eq(4L));
        verify(jdbc).queryForList(contains("o.user_deleted=0 AND d.buyer_id=?"),eq(Long.class),eq(3L),eq(1L),eq(2L),eq(4L));
        verifyNoMoreInteractions(jdbc);
    }

    @Test void staleDecisionIsRejectedAndAdminCannotImpersonateBuyer() {
        var jdbc=mock(JdbcTemplate.class);
        var service=new ComplaintService(jdbc);
        when(jdbc.queryForList(contains("FROM order_dispute WHERE"),eq(Long.class),eq(3L))).thenReturn(List.of(3L));
        when(jdbc.queryForList(contains("SELECT revision,phase"),eq(3L)))
                .thenReturn(List.of(Map.of("revision",2,"phase","REVIEW")));
        assertThrows(CheckoutException.class,()->service.handle(3,8,"UPHOLD",1,"核对"));
        assertThrows(BadRequestException.class,()->service.handle(3,8,"EVIDENCE",2,"说明"));
        verify(jdbc,never()).update(anyString(),any(Object[].class));
    }

    @Test void platformDataRequiresActivePlatformRole() {
        UserContext.setUser(7L);
        var jdbc=mock(JdbcTemplate.class);
        var complaints=mock(ComplaintService.class);
        var audit=mock(OperationAuditService.class);
        var controller=new OrderSupportController(mock(StorePackageService.class),jdbc,complaints,audit);
        assertThrows(ForbiddenException.class,()->controller.complaints(null,null,null,null,1));
        assertThrows(ForbiddenException.class,()->controller.audit(null,null,null,null,1));
        verifyNoInteractions(complaints,audit);
    }
}
