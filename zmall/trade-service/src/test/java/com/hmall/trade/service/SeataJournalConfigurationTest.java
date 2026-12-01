package com.hmall.trade.service;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import javax.sql.DataSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class SeataJournalConfigurationTest {
    private final ApplicationContextRunner context=new ApplicationContextRunner()
            .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
            .withUserConfiguration(SeataDecisionJournal.class, SeataGlobalCommitVerifier.class,
                    ReplenishmentSalesReadService.class);
    @Test void defaultModeStartsReplenishmentReadWithoutJournalPool() {
        context.run(app -> {
            assertNull(app.getStartupFailure());
            assertTrue(app.getBeansOfType(SeataDecisionJournal.class).isEmpty());
            assertEquals(1, app.getBeansOfType(SeataGlobalCommitVerifier.class).size());
            assertEquals(1, app.getBeansOfType(ReplenishmentSalesReadService.class).size());
        });
    }
    @Test void journalIsSeparateOptInAndCannotReplaceApplicationDataSource() {
        context.run(app->{
            assertNull(app.getStartupFailure()); assertEquals(1,app.getBeansOfType(SeataGlobalCommitVerifier.class).size());
            assertTrue(app.getBeansOfType(SeataDecisionJournal.class).isEmpty()); assertTrue(app.getBeansOfType(DataSource.class).isEmpty());
        });
    }
    @Test void enablingJournalRequiresExplicitConnectionCredentials() {
        context.withPropertyValues("mallwork.inventory.seata-journal.enabled=true")
                .run(app->assertNotNull(app.getStartupFailure()));
    }
}
