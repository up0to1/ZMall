package com.hmall.common.connector;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import java.time.Clock;

/** Explicitly imported by the JDBC-backed item and trade services, not component-scanned by other applications. */
public class ConnectorAuthConfiguration {
    @Bean
    ConnectorCredentialRegistry connectorCredentialRegistry(
            @Value("${mallwork.connector.credentials-json:[]}") String credentialsJson,
            ObjectMapper mapper, JdbcTemplate jdbc) {
        return ConnectorCredentialRegistry.fromJson(credentialsJson, mapper, credential -> {
            long merchant=credential.getAccessContext().getMerchantId();
            return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM `hm-social`.shop_governance g "
                    +"WHERE g.merchant_id=? AND g.state IN ('ACTIVE','FROZEN') AND ?=(SELECT COALESCE(MAX(a.id),0) "
                    +"FROM `hm-social`.merchant_governance_audit a WHERE a.merchant_id=g.merchant_id AND a.action='DELETE'))",
                    Boolean.class,merchant,credential.getShopGeneration()));
        });
    }

    @Bean
    JdbcConnectorNonceStore connectorNonceStore(JdbcTemplate jdbc) {
        return new JdbcConnectorNonceStore(jdbc);
    }

    @Bean
    ConnectorRequestAuthenticator connectorRequestAuthenticator(ConnectorCredentialRegistry credentials,
                                                                  JdbcConnectorNonceStore nonces) {
        return new ConnectorRequestAuthenticator(credentials, nonces, Clock.systemUTC());
    }
}
