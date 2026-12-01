package com.hmall.item.inventory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.common.connector.ConnectorCredentialRegistry;
import com.hmall.common.connector.GlobalCommitVerifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.client.RestTemplate;

/** Outbound delivery requires both receiver configuration and signed merchant credentials. */
@Configuration
public class ConnectorRelayConfiguration {
    @Bean
    @ConditionalOnProperty(prefix = "mallwork.connector", name = {"webhook-url","credentials-json"})
    ConnectorOutboxRelay connectorOutboxRelay(JdbcTemplate jdbc, org.springframework.transaction.PlatformTransactionManager tx,
            GlobalCommitVerifier commits, ConnectorCredentialRegistry credentials, ObjectMapper json,
            @Value("${mallwork.connector.webhook-url}") String url) {
        return new ConnectorOutboxRelay(new JdbcConnectorOutboxStore(jdbc, tx), commits,
                new SignedConnectorWebhookPublisher(url, new RestTemplate(), json, credentials, java.time.Clock.systemUTC()));
    }

    @Bean
    @ConditionalOnProperty(prefix = "mallwork.connector", name = {"webhook-url","credentials-json"})
    RelaySchedule connectorRelaySchedule(ConnectorOutboxRelay relay) { return new RelaySchedule(relay); }

    static final class RelaySchedule {
        private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(RelaySchedule.class);
        private final ConnectorOutboxRelay relay;
        RelaySchedule(ConnectorOutboxRelay relay) { this.relay = relay; }
        @Scheduled(fixedDelayString = "${mallwork.connector.relay-delay-ms:1000}")
        public void dispatch() {
            try { relay.relayBatch(100); }
            catch (RuntimeException unavailable) {
                LOG.warn("Connector event relay batch deferred ({})", unavailable.getClass().getSimpleName());
            }
        }
    }
}
