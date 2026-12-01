package com.hmall.item.inventory;

import com.hmall.common.connector.InventoryCommandSignature;
import com.hmall.common.config.JsonConfig;
import com.hmall.common.advice.CommonExceptionAdvice;
import com.hmall.api.dto.InventoryCommandDTO;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.item.controller.InventoryCommandController;
import org.junit.jupiter.api.*;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class InventoryCommandHttpTest {
    private static final String KEY = "test-only-inventory-service-key-32bytes";
    private static final String PATH = "/items/internal/inventory/commands";
    private MysqlFixture fixture;
    private MockMvc http;
    private final String deduct = "{\"operationKey\":\"order:900\",\"operationType\":\"DEDUCT\",\"lines\":["
            + "{\"orderLineRef\":\"900:101\",\"itemId\":1,\"skuId\":101,\"num\":2}]}";

    @BeforeEach void setup() throws Exception {
        fixture = MysqlFixture.open(); fixture.seedLegacy(); fixture.migrate();
        fixture.prepareCacheBaseline();
        var source = new SingleConnectionDataSource(fixture.db, true);
        var commands = new InventoryCommandService(new JdbcTemplate(source), new DataSourceTransactionManager(source));
        http = MockMvcBuilders.standaloneSetup(new InventoryCommandController(commands, KEY))
                .setControllerAdvice(new CommonExceptionAdvice()).build();
    }
    @AfterEach void cleanup() throws Exception { if (fixture != null) fixture.close(); }

    private MockHttpServletRequestBuilder signed(String content) {
        String time = Long.toString(Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString();
        return post(PATH).contentType(MediaType.APPLICATION_JSON).content(content)
                .header("X-Inventory-Timestamp", time).header("X-Inventory-Nonce", nonce)
                .header("X-Inventory-Signature", InventoryCommandSignature.sign(KEY, "POST", PATH, time, nonce,
                        content.getBytes(StandardCharsets.UTF_8)));
    }
    @Test void serviceSignatureIsRequiredEvenWithSpoofedUserInfo() throws Exception {
        http.perform(post(PATH).header("user-info", "7").contentType(MediaType.APPLICATION_JSON).content(deduct))
                .andExpect(status().isUnauthorized());
        http.perform(signed(deduct).content(deduct.replace("\"num\":2", "\"num\":3")))
                .andExpect(status().isUnauthorized());
        assertEquals(5, fixture.scalar("SELECT stock FROM sku WHERE id=101"));
    }
    @Test void authenticatedRetryDoesNotDeductTwiceAndPayloadConflictIs409() throws Exception {
        http.perform(signed(deduct)).andExpect(status().isOk());
        http.perform(signed(deduct)).andExpect(status().isOk());
        http.perform(signed(deduct.replace("\"num\":2", "\"num\":3"))).andExpect(status().isConflict());
        assertEquals(3, fixture.scalar("SELECT stock FROM sku WHERE id=101"));
        assertEquals(1, fixture.scalar("SELECT COUNT(*) FROM inventory_movement"));
    }
    @Test void acceptsTradeServiceLongSerializationWithoutCoercingQuantity() throws Exception {
        var builder = new Jackson2ObjectMapperBuilder();
        new JsonConfig().jackson2ObjectMapperBuilderCustomizer().customize(builder);
        String payload = builder.build().writeValueAsString(new ObjectMapper().readValue(deduct, InventoryCommandDTO.class));
        org.junit.jupiter.api.Assertions.assertTrue(payload.contains("\"skuId\":\"101\""));
        http.perform(signed(payload.replace("\"num\":2", "\"num\":\"2\""))).andExpect(status().isBadRequest());
        http.perform(signed(payload)).andExpect(status().isOk());
        assertEquals(3, fixture.scalar("SELECT stock FROM sku WHERE id=101"));
    }
    @Test void tradeCredentialCannotReceiveAdjustOrCoerceFractionalQuantity() throws Exception {
        http.perform(signed(deduct.replace("DEDUCT", "RECEIVE"))).andExpect(status().isForbidden());
        http.perform(signed(deduct.replace("DEDUCT", "ADJUST"))).andExpect(status().isForbidden());
        http.perform(signed(deduct.replace("DEDUCT", "SET_STATUS"))).andExpect(status().isForbidden());
        http.perform(signed(deduct.replace("DEDUCT", "LEGACY_ADJUST"))).andExpect(status().isForbidden());
        http.perform(signed(deduct.replace("\"num\":2", "\"num\":1.5"))).andExpect(status().isBadRequest());
        assertEquals(5, fixture.scalar("SELECT stock FROM sku WHERE id=101"));
    }
}
