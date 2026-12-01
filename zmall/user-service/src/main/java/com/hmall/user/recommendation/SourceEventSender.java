package com.hmall.user.recommendation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import com.hmall.user.authority.SourceAuthSignature;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

@Component
public class SourceEventSender {
    public static final String PATH = "/recommendation/v1/events";
    private final String endpoint;
    private final String keyId;
    private final String secret;
    private final ObjectMapper mapper;
    private final HttpClient client;

    public SourceEventSender(String endpoint, String keyId, String secret, ObjectMapper mapper) {
        this(endpoint, keyId, secret, mapper, "");
    }

    @org.springframework.beans.factory.annotation.Autowired
    public SourceEventSender(@Value("${mallwork.recommendation-events.endpoint:}") String endpoint,
                             @Value("${mallwork.recommendation-events.key-id:}") String keyId,
                             @Value("${mallwork.recommendation-events.secret:}") String secret,
                             ObjectMapper mapper,
                             @Value("${mallwork.recommendation-events.ca-file:}") String caFile) {
        this.endpoint = endpoint;
        this.keyId = keyId;
        this.secret = secret;
        this.mapper = mapper;
        var builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER);
        if (caFile != null && !caFile.isBlank()) {
            try (var input = java.nio.file.Files.newInputStream(java.nio.file.Path.of(caFile))) {
                var certificates = java.security.cert.CertificateFactory.getInstance("X.509").generateCertificates(input);
                if (certificates.isEmpty()) throw new java.security.GeneralSecurityException();
                var store = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType());
                store.load(null, null);
                int index = 0;
                for (var certificate : certificates) store.setCertificateEntry("source-" + index++, certificate);
                var trust = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
                trust.init(store);
                var tls = javax.net.ssl.SSLContext.getInstance("TLS");
                tls.init(null, trust.getTrustManagers(), null);
                builder.sslContext(tls);
            } catch (java.io.IOException | java.security.GeneralSecurityException invalid) {
                throw new IllegalStateException("Invalid recommendation source CA");
            }
        }
        this.client = builder.build();
    }

    public void requireConfigured() {
        try {
            URI target = URI.create(endpoint);
            if (!"https".equals(target.getScheme()) || target.getHost() == null
                    || !PATH.equals(target.getRawPath()) || target.getRawQuery() != null
                    || target.getRawFragment() != null || target.getRawUserInfo() != null
                    || !keyId.matches("[A-Za-z0-9._-]{1,128}")
                    || secret.getBytes(StandardCharsets.UTF_8).length < 32) {
                throw new IllegalArgumentException();
            }
        } catch (RuntimeException invalid) {
            throw new IllegalStateException("Source event destination credentials are not configured");
        }
    }

    public String send(String payload) throws Exception {
        requireConfigured();
        byte[] body = payload.getBytes(StandardCharsets.UTF_8);
        String timestamp = Long.toString(Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString().replace("-", "");
        HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(3))
                .header("Content-Type", "application/json")
                .header("X-Source-Key-Id", keyId).header("X-Source-Timestamp", timestamp)
                .header("X-Source-Nonce", nonce)
                .header("X-Source-Signature", sign(secret, body, timestamp, nonce))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        HttpResponse<byte[]> response = client.send(request, info -> new LimitedReply());
        {
            byte[] reply = response.body();
            int status = response.statusCode();
            if (status == 200 || status == 202) {
                JsonNode value = mapper.readTree(reply);
                String result = value.path("status").asText();
                if ("accepted".equals(result) || "duplicate".equals(result)) return "SENT";
                if ("rejected".equals(result) || "quarantined".equals(result)) return "REJECTED";
                return "RETRY";
            }
            if (status == 403) return "CANCELLED";
            if (status == 400 || status == 413 || status == 415 || status == 422) return "REJECTED";
            return "RETRY";
        }
    }

    public boolean consentCallback(String clientId, String clientSecret, Map<String,Object> payload, String operation) throws Exception {
        requireConfigured();
        if (clientSecret == null || clientSecret.length() < 32) return false;
        String path = "/internal/recommendation/source-consent";
        URI target = URI.create(endpoint).resolve(path);
        byte[] body = mapper.writeValueAsBytes(payload);
        String timestamp = Long.toString(Instant.now().toEpochMilli());
        String nonce = UUID.randomUUID().toString().replace("-", "");
        HttpRequest request = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(3))
                .header("Content-Type", "application/json").header("X-Source-Client-Id", clientId)
                .header("X-Source-Timestamp", timestamp).header("X-Source-Nonce", nonce)
                .header("X-Source-Signature", SourceAuthSignature.sign(clientId, "POST", path, timestamp, nonce, body, clientSecret))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        HttpResponse<byte[]> response = client.send(request, info -> new LimitedReply());
        if (response.statusCode() != 200) return false;
        JsonNode reply = mapper.readTree(response.body());
        return reply.path("revoke".equals(operation) ? "revoked" : "active").isBoolean()
                && reply.path("revoke".equals(operation) ? "revoked" : "active").booleanValue();
    }

    private static class LimitedReply implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private long received;
        @Override public CompletionStage<byte[]> getBody() { return delegate.getBody(); }
        @Override public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            delegate.onSubscribe(value);
        }
        @Override public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) received += buffer.remaining();
            if (received > 4096) {
                subscription.cancel();
                delegate.onError(new IllegalStateException("Source event reply exceeds limit"));
            } else {
                delegate.onNext(buffers);
            }
        }
        @Override public void onError(Throwable error) { delegate.onError(error); }
        @Override public void onComplete() { delegate.onComplete(); }
    }

    public static String sign(String secret, byte[] body, String timestamp, String nonce) throws Exception {
        String canonical = "POST\n" + PATH + "\n" + timestamp + "\n" + nonce + "\n"
                + hex(MessageDigest.getInstance("SHA-256").digest(body));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return hex(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
    }

    private static String hex(byte[] bytes) {
        StringBuilder encoded = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) encoded.append(String.format(Locale.ROOT, "%02x", value & 255));
        return encoded.toString();
    }
}
