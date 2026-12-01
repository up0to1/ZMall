package com.hmall.item.inventory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.common.connector.ConnectorCredential;
import com.hmall.common.connector.ConnectorCredentialRegistry;
import com.hmall.common.connector.ConnectorSignatureVerifier;
import org.springframework.http.*;
import org.springframework.web.client.RestTemplate;
import java.net.URI;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.*;

/** At-least-once signed webhook transport. Only HTTPS is accepted outside loopback development. */
public final class SignedConnectorWebhookPublisher implements ConnectorOutboxRelay.Publisher {
    private final URI destination;
    private final RestTemplate http;
    private final ObjectMapper json;
    private final ConnectorCredentialRegistry credentials;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public SignedConnectorWebhookPublisher(String destination, RestTemplate http, ObjectMapper json,
                                           ConnectorCredentialRegistry credentials, Clock clock) {
        this.destination = URI.create(Objects.requireNonNull(destination, "destination"));
        if (!"https".equalsIgnoreCase(this.destination.getScheme()) && !isLoopback(this.destination.getHost())) {
            throw new IllegalArgumentException("Connector webhook must use HTTPS outside loopback");
        }
        if (this.destination.getUserInfo() != null || this.destination.getHost() == null) {
            throw new IllegalArgumentException("Invalid connector webhook destination");
        }
        this.http = Objects.requireNonNull(http, "http"); this.json = Objects.requireNonNull(json, "json");
        this.credentials = Objects.requireNonNull(credentials, "credentials"); this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override public void publish(ConnectorOutboxRelay.Event event) {
        try {
            ConnectorCredential credential = credentials.requireMerchantScope(event.getMerchantId(), "events:write");
            JsonNode payload = json.readTree(event.getPayload());
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("event_id", event.getEventId()); envelope.put("event_type", event.getEventType());
            envelope.put("merchant_id", Long.toString(event.getMerchantId()));
            envelope.put("store_id", credential.getAccessContext().getStoreId());
            envelope.put("resource_id", event.getResourceId());
            envelope.put("resource_revision", event.getResourceRevision()); envelope.put("payload", payload);
            byte[] body = json.writeValueAsBytes(envelope);
            String timestamp = Long.toString(clock.instant().getEpochSecond());
            byte[] nonceBytes = new byte[24]; random.nextBytes(nonceBytes);
            String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(nonceBytes);
            String pathAndQuery = destination.getRawPath() == null || destination.getRawPath().isEmpty() ? "/" : destination.getRawPath();
            if (destination.getRawQuery() != null) pathAndQuery += "?" + destination.getRawQuery();
            String signature = credential.sign("POST", pathAndQuery, timestamp, nonce, body);
            HttpHeaders headers = new HttpHeaders(); headers.setContentType(MediaType.APPLICATION_JSON);
            headers.set("X-Connector-Key-Id", credential.getKeyId()); headers.set("X-Connector-Timestamp", timestamp);
            headers.set("X-Connector-Nonce", nonce); headers.set("X-Connector-Signature", signature);
            ResponseEntity<Void> response = http.exchange(destination, HttpMethod.POST, new HttpEntity<>(body, headers), Void.class);
            if (!response.getStatusCode().is2xxSuccessful()) throw new IllegalStateException("Webhook receiver rejected event");
        } catch (RuntimeException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalStateException("Unable to encode connector webhook", error);
        }
    }

    private static boolean isLoopback(String host) {
        return "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "::1".equals(host);
    }
}
