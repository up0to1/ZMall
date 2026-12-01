package com.hmall.item.inventory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.common.connector.*;
import com.hmall.item.controller.*;
import com.hmall.item.replenishment.AgentConnectorService;
import com.hmall.item.replenishment.MerchantReplenishmentService;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

class ConnectorWiringTest {
    private static final String SECRET = "local-test-signature-material-32-bytes";
    private ApplicationContextRunner context(boolean legacyFalse) {
        var context = new ApplicationContextRunner().withUserConfiguration(ConnectorAuthConfiguration.class,
                ConnectorInventoryCommandController.class, ConnectorCatalogController.class, AgentConnectorController.class,
                ConnectorInventoryCommandService.class, ConnectorReadService.class, AgentConnectorService.class,
                ConnectorRelayConfiguration.class)
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
                .withBean(InventoryCommandService.class, () -> mock(InventoryCommandService.class))
                .withBean(SignedConnectorInventorySourceAuthorizer.class, () -> mock(SignedConnectorInventorySourceAuthorizer.class))
                .withBean(MerchantReplenishmentService.class, () -> mock(MerchantReplenishmentService.class))
                .withBean(GlobalCommitVerifier.class, () -> xid -> GlobalCommitVerifier.CommitState.UNKNOWN);
        return legacyFalse ? context.withPropertyValues("mallwork.connector.enabled=false") : context;
    }

    private MockHttpServletRequestBuilder signed(String path) {
        String timestamp = Long.toString(Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString();
        return get(path).header("X-Connector-Key-Id","shop-test").header("X-Connector-Timestamp",timestamp)
                .header("X-Connector-Nonce",nonce).header("X-Connector-Signature",
                        ConnectorSignatureVerifier.sign(SECRET,"GET",path,timestamp,nonce,new byte[0]));
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void noCredentialRejectsEvenSignedRequests(boolean legacyFalse) {
        context(legacyFalse).run(app -> {
            assertThat(app).hasSingleBean(AgentConnectorController.class).hasSingleBean(ConnectorInventoryCommandController.class)
                    .doesNotHaveBean(ConnectorOutboxRelay.class);
            clearInvocations(app.getBean(JdbcTemplate.class));
            standaloneSetup(app.getBean(ConnectorCatalogController.class)).build()
                    .perform(signed("/connector/v1/catalog")).andExpect(status().isUnauthorized());
            verifyNoInteractions(app.getBean(JdbcTemplate.class));
        });
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void signedRequestNeedsCurrentShopAndExactScope(boolean legacyFalse) {
        context(legacyFalse).withPropertyValues("mallwork.connector.credentials-json=[{\"key_id\":\"shop-test\",\"secret\":\""
                +SECRET+"\",\"merchant_id\":7,\"store_id\":\"7\",\"scopes\":[\"catalog:read\"]}]").run(app -> {
            var jdbc=app.getBean(JdbcTemplate.class);
            var http=standaloneSetup(app.getBean(ConnectorCatalogController.class)).build();
            http.perform(signed("/connector/v1/catalog")).andExpect(status().isUnauthorized());
            when(jdbc.queryForObject(contains("shop_governance"),eq(Boolean.class),eq(7L),eq(0L))).thenReturn(true);
            when(jdbc.queryForObject(contains("MAX(id)"),eq(Long.class),eq(7L))).thenReturn(0L);
            http.perform(get("/connector/v1/catalog")).andExpect(status().isUnauthorized());
            http.perform(signed("/connector/v1/inventory")).andExpect(status().isForbidden());
            http.perform(signed("/connector/v1/catalog")).andExpect(status().isOk());
            verify(jdbc).queryForObject(contains("FROM item WHERE creater=?"),eq(Long.class),eq(7L));
        });
    }
}
