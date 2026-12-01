package com.hmall.item.inventory;

import com.hmall.api.dto.InventoryCommandDTO;
import com.hmall.api.dto.InventoryCommandLineDTO;
import com.hmall.api.dto.InventoryCommandResultDTO;
import com.hmall.common.connector.ConnectorAccessContext;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConnectorInventoryCommandAuthorizationTest {
    @Test
    void inventoryCommandFailsClosedWhenNoCurrentSourceAuthorityCheckIsConfigured() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<Long>>any(), eq(101L)))
                .thenReturn(List.of(1L));
        InventoryCommandService commandWriter = mock(InventoryCommandService.class);
        ConnectorInventoryCommandService service = new ConnectorInventoryCommandService(commandWriter, jdbc);

        InventoryAuthorizationException error = assertThrows(InventoryAuthorizationException.class,
                () -> service.execute(new ConnectorAccessContext("mallwork-store-7", 7L, "shop-7",
                                Set.of("inventory:write")), receiveCommand(999L)));

        org.junit.jupiter.api.Assertions.assertEquals("当前操作者的 ZMall 库存权限未核验", error.getMessage());
        verify(commandWriter, never()).execute(any(InventoryCommandDTO.class));
    }

    @Test
    void currentPermissionDenialStopsBeforeSkuLookupOrInventoryTransaction() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        InventoryCommandService commandWriter = mock(InventoryCommandService.class);
        ConnectorInventorySourceAuthorizer authorizer = mock(ConnectorInventorySourceAuthorizer.class);
        doThrow(new InventoryAuthorizationException("no current permission"))
                .when(authorizer).requireCurrentPermission(999L, 7L, "RECEIVE",
                        "mallwork:receive:confirmation-1");
        ConnectorInventoryCommandService service = new ConnectorInventoryCommandService(commandWriter, jdbc, authorizer);

        assertThrows(InventoryAuthorizationException.class,
                () -> service.execute(new ConnectorAccessContext("mallwork-store-7", 7L, "shop-7",
                        Set.of("inventory:write")), receiveCommand(999L)));

        org.mockito.Mockito.verifyNoInteractions(jdbc, commandWriter);
    }

    @Test
    void currentPermissionIsCheckedForTheActorStoreAndOperationBeforeInventoryLookup() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<Long>>any(), eq(101L)))
                .thenReturn(List.of(1L));
        InventoryCommandService commandWriter = mock(InventoryCommandService.class);
        InventoryCommandResultDTO expected = new InventoryCommandResultDTO();
        expected.setStatus("SUCCEEDED");
        when(commandWriter.execute(any(InventoryCommandDTO.class))).thenReturn(expected);
        ConnectorInventorySourceAuthorizer authorizer = mock(ConnectorInventorySourceAuthorizer.class);
        ConnectorInventoryCommandService service = new ConnectorInventoryCommandService(commandWriter, jdbc, authorizer, merchant -> assertEquals(7L, merchant));

        InventoryCommandResultDTO actual = service.execute(new ConnectorAccessContext("mallwork-store-7", 7L,
                "shop-7", Set.of("inventory:write")), receiveCommand(41L));

        assertEquals("SUCCEEDED", actual.getStatus());
        var sequence = inOrder(authorizer, jdbc, commandWriter);
        sequence.verify(authorizer).requireCurrentPermission(41L, 7L, "RECEIVE",
                "mallwork:receive:confirmation-1");
        sequence.verify(jdbc).query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<Long>>any(), eq(101L));
        sequence.verify(commandWriter).execute(org.mockito.ArgumentMatchers.argThat(command ->
                command.getActorUserId().equals(41L) && command.getMerchantId().equals(7L)
                        && "MALLWORK_AGENT".equals(command.getRequestOrigin())
                        && "mallwork-store-7".equals(command.getOriginClientId())));
    }

    private InventoryCommandDTO receiveCommand(long actorUserId) {
        InventoryCommandDTO command = new InventoryCommandDTO();
        command.setOperationKey("mallwork:receive:confirmation-1");
        command.setOperationType("RECEIVE");
        command.setActorUserId(actorUserId);
        command.setConfirmationId("d33d9308a42f47f1987b9e6a79e3a831");
        command.setConfirmationHash("a".repeat(64));
        command.setReasonCode("MALLWORK_RECEIVE");
        command.setReasonText("补充到货");
        command.setExpectedRevisions(Map.of("101", 0L));
        InventoryCommandLineDTO line = new InventoryCommandLineDTO();
        line.setSkuId(101L);
        line.setNum(2);
        command.setLines(List.of(line));
        return command;
    }
}
