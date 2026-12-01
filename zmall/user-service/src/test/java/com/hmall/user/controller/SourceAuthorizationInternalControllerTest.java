package com.hmall.user.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.user.authority.SourceAuthAuthenticator;
import com.hmall.user.authority.SourceAuthProperties;
import com.hmall.user.authority.SourceAuthSignature;
import com.hmall.user.authority.SourceAuthorizationCheckRequest;
import com.hmall.user.authority.SourceAuthorizationDecisionResponse;
import com.hmall.user.authority.SourceAuthorizationDecisionService;
import com.hmall.user.authority.SourceAuthorizationEvaluator;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.dao.DataAccessResourceFailureException;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SourceAuthorizationInternalControllerTest {
    private static final String PATH = "/users/internal/source-authority/check";
    private static final String SECRET = "0123456789abcdef0123456789abcdef";

    @Test
    void endpointRequiresSignedServiceRequestBeforeReturningDecision() throws Exception {
        SourceAuthorizationCheckRequest request = validRequest();
        byte[] body = new ObjectMapper().writeValueAsBytes(request);
        String timestamp = String.valueOf(System.currentTimeMillis());
        String nonce = UUID.randomUUID().toString().replace("-", "");
        String signature = SourceAuthSignature.sign("mall-work", "POST", PATH, timestamp, nonce, body, SECRET);
        SourceAuthorizationDecisionService decisionService = mock(SourceAuthorizationDecisionService.class);
        SourceAuthorizationDecisionResponse response = SourceAuthorizationDecisionResponse.from(request,
                new SourceAuthorizationEvaluator.Decision(true, "ALLOW", "store-1", 1L, 2L, 3L),
                UUID.randomUUID().toString(), Instant.now());
        when(decisionService.decide(eq("mall-work"), any())).thenReturn(response);
        SourceAuthorizationInternalController controller = controller(decisionService);

        ResponseEntity<?> result = controller.check("mall-work", timestamp, nonce, signature, body, servletRequest());

        assertEquals(HttpStatus.OK, result.getStatusCode());
        verify(decisionService).decide(eq("mall-work"), any());
    }

    @Test
    void allowResponseEchoesTheExactAuthorizedRequestProjection() throws Exception {
        SourceAuthorizationCheckRequest request = validRequest();
        SourceAuthorizationDecisionResponse response = SourceAuthorizationDecisionResponse.from(request,
                new SourceAuthorizationEvaluator.Decision(true, "ALLOW", "store-1", 1L, 2L, 3L),
                "decision-1", Instant.parse("2026-10-25T08:00:00Z"));
        Map<String, Object> payload = new ObjectMapper().convertValue(response, Map.class);

        assertEquals(41L, payload.get("subjectUserId"));
        assertEquals("store-1", payload.get("requestedResourceId"));
        assertEquals("catalog.item.read", payload.get("capability"));
        assertEquals("merchant_catalog", payload.get("purpose"));
        assertTrue(((java.util.Collection<?>) payload.get("authorizedFields")).contains("name"));
    }

    @Test
    void invalidSignatureNeverCallsAuthorizationDecisionService() throws Exception {
        SourceAuthorizationDecisionService decisionService = mock(SourceAuthorizationDecisionService.class);
        SourceAuthorizationInternalController controller = controller(decisionService);
        byte[] body = new ObjectMapper().writeValueAsBytes(validRequest());
        String timestamp = String.valueOf(System.currentTimeMillis());
        String nonce = UUID.randomUUID().toString().replace("-", "");

        ResponseEntity<?> result = controller.check("mall-work", timestamp, nonce, "0".repeat(64), body,
                servletRequest());

        assertEquals(HttpStatus.UNAUTHORIZED, result.getStatusCode());
        verify(decisionService, never()).decide(any(), any());
    }

    @Test
    void queryStringIsRejectedBecauseItIsNotPartOfTheCanonicalRequest() throws Exception {
        SourceAuthorizationDecisionService decisionService = mock(SourceAuthorizationDecisionService.class);
        SourceAuthorizationInternalController controller = controller(decisionService);
        MockHttpServletRequest servletRequest = servletRequest();
        servletRequest.setQueryString("role=admin");

        ResponseEntity<?> result = controller.check("mall-work", "1", "bad", "bad", new byte[0], servletRequest);

        assertEquals(HttpStatus.BAD_REQUEST, result.getStatusCode());
        verify(decisionService, never()).decide(any(), any());
    }

    @Test
    void nonceStoreOutageFailsClosedAsUnavailable() throws Exception {
        SourceAuthorizationDecisionService decisionService = mock(SourceAuthorizationDecisionService.class);
        SourceAuthAuthenticator authenticator = mock(SourceAuthAuthenticator.class);
        doThrow(new DataAccessResourceFailureException("nonce store unavailable")).when(authenticator)
                .authenticate(eq("mall-work"), eq("123"), eq("abcdefghijklmnop"), eq("signature"),
                        eq("POST"), eq(PATH), any());
        SourceAuthorizationInternalController controller = new SourceAuthorizationInternalController(
                authenticator, decisionService, new ObjectMapper());
        byte[] body = new ObjectMapper().writeValueAsBytes(validRequest());

        ResponseEntity<?> result = controller.check("mall-work", "123", "abcdefghijklmnop", "signature", body,
                servletRequest());

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, result.getStatusCode());
        verify(decisionService, never()).decide(any(), any());
    }

    private SourceAuthorizationInternalController controller(SourceAuthorizationDecisionService decisionService) {
        SourceAuthProperties properties = new SourceAuthProperties();
        Map<String, String> secrets = new HashMap<>();
        secrets.put("mall-work", SECRET);
        properties.setClientSecrets(secrets);
        SourceAuthAuthenticator authenticator = new SourceAuthAuthenticator(properties,
                (clientId, nonce, expiresAt) -> true);
        return new SourceAuthorizationInternalController(authenticator, decisionService, new ObjectMapper());
    }

    private SourceAuthorizationCheckRequest validRequest() {
        SourceAuthorizationCheckRequest request = new SourceAuthorizationCheckRequest();
        request.setSourceInstanceId("zmall-primary");
        request.setSubjectUserId(41L);
        request.setResourceType("STORE");
        request.setResourceId("store-1");
        request.setCapability("catalog.item.read");
        request.setPurpose("merchant_catalog");
        request.setFields(new HashSet<>(Collections.singleton("name")));
        request.setCorrelationId("test-correlation");
        return request;
    }

    private MockHttpServletRequest servletRequest() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setMethod("POST");
        request.setRequestURI(PATH);
        return request;
    }
}
