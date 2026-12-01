package com.hmall.item.inventory;

import com.hmall.api.dto.InventoryCommandDTO;
import com.hmall.api.dto.InventoryCommandLineDTO;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class InventoryCommandEligibilityTest {
    @Test
    void deletedParentIsRejectedInsideInventoryTransactionBeforeSkuMutation() throws Exception {
        RecordingJdbcTemplate jdbc = new RecordingJdbcTemplate();
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        InventoryCommandService service = new InventoryCommandService(jdbc, transactionManager);
        InventoryCommandDTO command = receiveCommand();
        var hashMethod = InventoryCommandService.class.getDeclaredMethod("payloadHash", InventoryCommandDTO.class);
        hashMethod.setAccessible(true);
        jdbc.operationHash = (String) hashMethod.invoke(service, command);
        Map<String, Object> deletedProduct = new HashMap<>();
        deletedProduct.put("id", 1L);
        deletedProduct.put("status", 3);
        deletedProduct.put("creater", 7L);
        deletedProduct.put("item_type", 1);
        jdbc.products = List.of(deletedProduct);

        assertThrows(IllegalArgumentException.class, () -> service.execute(command));

        org.junit.jupiter.api.Assertions.assertEquals(1, jdbc.queryForListCalls);
    }

    private static InventoryCommandDTO receiveCommand() {
        InventoryCommandDTO command = new InventoryCommandDTO();
        command.setOperationKey("receive:deleted-item");
        command.setOperationType("RECEIVE");
        command.setMerchantId(7L);
        InventoryCommandLineDTO line = new InventoryCommandLineDTO();
        line.setItemId(1L);
        line.setSkuId(101L);
        line.setNum(2);
        line.setOrderLineRef("line:1");
        command.setLines(List.of(line));
        return command;
    }

    private static final class RecordingJdbcTemplate extends JdbcTemplate {
        private String operationHash;
        private List<Map<String, Object>> products;
        private int queryForListCalls;

        @Override
        public int update(String sql, Object... args) {
            return 1;
        }

        @Override
        public Map<String, Object> queryForMap(String sql, Object... args) {
            Map<String, Object> operation = new HashMap<>();
            operation.put("id", 9L);
            operation.put("payload_hash", operationHash);
            operation.put("status", "PENDING");
            operation.put("result_json", null);
            return operation;
        }

        @Override
        public List<Map<String, Object>> queryForList(String sql, Object... args) {
            queryForListCalls++;
            return products;
        }
    }
}
