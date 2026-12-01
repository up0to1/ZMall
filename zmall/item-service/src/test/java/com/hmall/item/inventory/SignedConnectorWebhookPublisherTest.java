package com.hmall.item.inventory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.common.connector.ConnectorCredential;
import com.hmall.common.connector.ConnectorCredentialRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;

import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class SignedConnectorWebhookPublisherTest {
    @Test void signedEnvelopeCarriesTheStoreBoundToTheServerCredential() {
        RestTemplate http = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(http);
        server.expect(requestTo("http://localhost/events"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("{\"merchant_id\":\"9\",\"store_id\":\"store-9\"}", false))
                .andRespond(withSuccess());

        ConnectorCredential credential = new ConnectorCredential(
                "key-1", "a-32-byte-test-secret-material-0001", 9L, "store-9",
                Collections.singleton("events:write"));
        SignedConnectorWebhookPublisher publisher = new SignedConnectorWebhookPublisher(
                "http://localhost/events", http, new ObjectMapper(),
                new ConnectorCredentialRegistry(Collections.singletonList(credential)),
                Clock.fixed(Instant.parse("2026-10-22T00:00:00Z"), ZoneOffset.UTC));

        publisher.publish(new ConnectorOutboxRelay.Event(
                "event-1", "inventory.level.changed", 9L, "sku-1", 4L, null, "{}"));

        server.verify();
    }
}
