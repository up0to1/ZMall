package com.hmall.trade.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.common.connector.ConnectorAuthConfiguration;
import com.hmall.common.connector.GlobalCommitVerifier;
import com.hmall.trade.controller.ConnectorSalesController;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

class ConnectorSalesWiringTest {
    @ParameterizedTest @ValueSource(booleans={false,true})
    void salesAndLedgerAreAvailableButUnauthenticatedReadsNeverReachJdbc(boolean legacyFalse) {
        var context = new ApplicationContextRunner().withUserConfiguration(ConnectorAuthConfiguration.class,
                ConnectorSalesController.class, ConnectorSalesService.class, SalesFactLedger.class)
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
                .withBean(GlobalCommitVerifier.class, () -> xid -> GlobalCommitVerifier.CommitState.UNKNOWN);
        if(legacyFalse) context=context.withPropertyValues("mallwork.connector.enabled=false");
        context.run(app -> {
            assertThat(app).hasSingleBean(SalesFactLedger.class).hasSingleBean(ConnectorSalesService.class);
            clearInvocations(app.getBean(JdbcTemplate.class));
            standaloneSetup(app.getBean(ConnectorSalesController.class)).build().perform(get("/connector/v1/sales"))
                    .andExpect(status().isUnauthorized());
            verifyNoInteractions(app.getBean(JdbcTemplate.class));
        });
    }
}
