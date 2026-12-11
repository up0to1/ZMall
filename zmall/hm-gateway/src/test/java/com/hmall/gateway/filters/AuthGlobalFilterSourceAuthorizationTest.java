package com.hmall.gateway.filters;

import com.hmall.common.config.JwtTool;
import com.hmall.gateway.authorization.CurrentSourceAuthorizationClient;
import com.hmall.gateway.authorization.SourceAuthorizationProperties;
import com.hmall.gateway.authorization.SourceAuthorizationRoutePolicy;
import com.hmall.gateway.authorization.UserTokenRevocationStore;
import com.hmall.gateway.authorization.CurrentAccountRoleClient;
import com.hmall.gateway.config.AuthProperties;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AuthGlobalFilterSourceAuthorizationTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"/shop/admin/applications/41/approve","/items/admin/legacy-returns/platform/11/close",
            "/items/admin/legacy-returns/platform/packages/11/close", "/api/v1/outfit/agent/platform-stats", "/api/v1/outfit/agent/platform-stats/evaluation"})
    void storeGovernanceRequiresPlatformRoleInBothAuthorizationModes(String path) {
        for (boolean sourceEnabled : List.of(false, true)) {
            for (int role : List.of(1, 2, 3)) {
                JwtTool jwt = mock(JwtTool.class);
                CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
                SourceAuthorizationProperties props = new SourceAuthorizationProperties();
                props.setEnabled(sourceEnabled);
                AuthGlobalFilter filter = filter(jwt, client, props, new AuthProperties());
                when(jwt.parseToken("token")).thenReturn(700L);
                when(jwt.parseRole("token")).thenReturn(role);
                List<ServerWebExchange> forwarded = new ArrayList<>();
                var exchange = MockServerWebExchange.from(MockServerHttpRequest.post(path)
                        .header("Authorization", "Bearer token").header("user-role", "3").header("user-info", "999"));
                filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();
                if (role == 3) {
                    assertEquals(1, forwarded.size());
                    assertEquals("700", forwarded.get(0).getRequest().getHeaders().getFirst("user-info"));
                    assertEquals("3", forwarded.get(0).getRequest().getHeaders().getFirst("user-role"));
                } else {
                    assertEquals(HttpStatus.FORBIDDEN, exchange.getResponse().getStatusCode());
                    assertEquals(0, forwarded.size());
                }
                verify(client, never()).check(any(), any(), any(), any());
            }
        }
    }

    @Test
    void storeGovernanceInternalEndpointsAreNeverPublic() {
        AuthGlobalFilter filter = filter(mock(JwtTool.class), mock(CurrentSourceAuthorizationClient.class),
                new SourceAuthorizationProperties(), new AuthProperties());
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/shop/internal/governance/41")
                .header("user-role", "3").header("user-info", "41"));
        filter.filter(exchange, request -> { throw new AssertionError("Internal governance endpoint exposed"); }).block();
        assertEquals(HttpStatus.NOT_FOUND, exchange.getResponse().getStatusCode());
    }

    @Test
    void activeCurrentCheckOverwritesClientIdentityHeadersAndDoesNotForwardRoleSnapshot() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        SourceAuthorizationProperties sourceProperties = enabledProperties();
        AuthGlobalFilter filter = filter(jwt, client, sourceProperties, new AuthProperties());
        when(jwt.parseToken("token")).thenReturn(41L);
        when(client.check(eq(41L), any(), eq("41"), any()))
                .thenAnswer(call -> Mono.just(validDecision(call, null)));
        List<ServerWebExchange> forwarded = new ArrayList<>();
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/addresses")
                .header("Authorization", "Bearer token")
                .header("user-info", "999")
                .header("user-role", "2"));

        filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();

        assertEquals(1, forwarded.size());
        assertEquals("41", forwarded.get(0).getRequest().getHeaders().getFirst("user-info"));
        assertNull(forwarded.get(0).getRequest().getHeaders().getFirst("user-role"));
        assertEquals("41", forwarded.get(0).getRequest().getHeaders().getFirst("source-actor-id"));
    }

    @Test
    void assignedStoreScopeIsSeparateFromTheManagerAccountIdentity() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        when(jwt.parseToken("token")).thenReturn(41L);
        when(client.check(eq(41L), any(), eq("2001"), any()))
                .thenAnswer(call -> Mono.just(validDecision(call, null)));
        List<ServerWebExchange> forwarded = new ArrayList<>();
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/merchant/dashboard")
                .header("Authorization", "Bearer token")
                .header("X-Source-Store-Id", "2001")
                .header("user-info", "999")
                .header("source-store-id", "888"));

        filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();

        assertEquals(1, forwarded.size());
        assertEquals("2001", forwarded.get(0).getRequest().getHeaders().getFirst("user-info"));
        assertEquals("41", forwarded.get(0).getRequest().getHeaders().getFirst("source-actor-id"));
        assertEquals("2001", forwarded.get(0).getRequest().getHeaders().getFirst("source-store-id"));
    }

    @Test
    void nonNumericStoreIdsAreRejectedBeforeReachingLegacyLongScopedServices() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        when(jwt.parseToken("token")).thenReturn(41L);
        when(client.check(eq(41L), any(), eq("store-us"), any()))
                .thenAnswer(call -> Mono.just(validDecision(call, null)));
        List<ServerWebExchange> forwarded = new ArrayList<>();
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/merchant/dashboard")
                .header("Authorization", "Bearer token")
                .header("X-Source-Store-Id", "store-us"));

        filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();

        assertEquals(HttpStatus.FORBIDDEN, exchange.getResponse().getStatusCode());
        assertEquals(0, forwarded.size());
    }

    @Test
    void storeIdsOutsideLegacyLongRangeAreRejectedBeforeForwarding() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        String tooLargeStoreId = "9223372036854775808";
        when(jwt.parseToken("token")).thenReturn(41L);
        when(client.check(eq(41L), any(), eq(tooLargeStoreId), any()))
                .thenAnswer(call -> Mono.just(validDecision(call, null)));
        List<ServerWebExchange> forwarded = new ArrayList<>();
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/merchant/dashboard")
                .header("Authorization", "Bearer token")
                .header("X-Source-Store-Id", tooLargeStoreId));

        filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();

        assertEquals(HttpStatus.FORBIDDEN, exchange.getResponse().getStatusCode());
        assertEquals(0, forwarded.size());
    }

    @Test
    void sourceOutageFailsClosedWithServiceUnavailable() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        when(jwt.parseToken("token")).thenReturn(41L);
        when(client.check(eq(41L), any(), eq("41"), any())).thenReturn(Mono.error(new IllegalStateException("offline")));
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/addresses")
                .header("Authorization", "Bearer token"));

        filter.filter(exchange, ignored -> Mono.empty()).block();

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, exchange.getResponse().getStatusCode());
    }

    @Test
    void connectorHmacBoundaryRemainsIndependentOfHumanAuthorization() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/connector/v1/catalog"));
        List<ServerWebExchange> forwarded = new ArrayList<>();

        filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();

        assertEquals(1, forwarded.size());
        verify(client, never()).check(any(), any(), any(), any());
        verify(jwt, never()).parseToken(any());
    }

    @Test
    void sourceAuthorityConnectorRouteUsesItsOwnSignedClientBoundary() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/connector/v1/authorization/check"));
        List<ServerWebExchange> forwarded = new ArrayList<>();

        filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();

        assertEquals(1, forwarded.size());
        verify(client, never()).check(any(), any(), any(), any());
        verify(jwt, never()).parseToken(any());
    }

    @Test
    void configuredExcludeCannotExposeInternalRefundRoute() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthProperties auth = new AuthProperties();
        auth.setExcludePaths(java.util.Collections.singletonList("/users/money/refund"));
        AuthGlobalFilter filter = filter(jwt, client, new SourceAuthorizationProperties(), auth);
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.put("/users/money/refund"));

        filter.filter(exchange, ignored -> Mono.empty()).block();

        assertEquals(HttpStatus.NOT_FOUND, exchange.getResponse().getStatusCode());
        verify(client, never()).check(any(), any(), any(), any());
        verify(jwt, never()).parseToken(any());
    }

    @Test
    void authenticatedWalletDebitRouteIsNotCallableThroughThePublicGateway() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthProperties auth = new AuthProperties();
        auth.setExcludePaths(java.util.Collections.singletonList("/users/money/deduct"));
        AuthGlobalFilter filter = filter(jwt, client, new SourceAuthorizationProperties(), auth);
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.put("/users/money/deduct")
                .header("Authorization", "Bearer valid-user-token"));
        List<ServerWebExchange> forwarded = new ArrayList<>();

        filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();

        assertEquals(HttpStatus.NOT_FOUND, exchange.getResponse().getStatusCode());
        assertEquals(0, forwarded.size());
        verify(client, never()).check(any(), any(), any(), any());
        verify(jwt, never()).parseToken(any());
    }

    @Test
    void internalSourceAuthorityHandlerCannotBeCalledDirectlyThroughTheGateway() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, new SourceAuthorizationProperties(), new AuthProperties());
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/users/internal/source-authority/check"));
        List<ServerWebExchange> forwarded = new ArrayList<>();

        filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();

        assertEquals(HttpStatus.NOT_FOUND, exchange.getResponse().getStatusCode());
        assertEquals(0, forwarded.size());
        verify(client, never()).check(any(), any(), any(), any());
        verify(jwt, never()).parseToken(any());
    }

    @Test
    void outfitRecommendationsAndFeedbackDoNotShareAnHourlyQuota() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        ClassPathResource local = new ClassPathResource("application.yml");
        yaml.setResources(local.exists() ? local : new ClassPathResource("application.yaml"));
        var properties = yaml.getObject();
        assertNotNull(properties);
        var matcher = new org.springframework.util.AntPathMatcher();
        var patterns = properties.stringPropertyNames().stream()
                .filter(k -> k.startsWith("hm.ratelimit.rules[") && k.endsWith(".path-pattern"))
                .map(properties::getProperty).collect(java.util.stream.Collectors.toList());
        assertTrue(patterns.contains("/api/v1/outfit/photo"));
        for (String endpoint : List.of("generate", "agent/recommend", "agent/feedback",
                "agent/accept", "agent/preference-memory")) {
            String path = "/api/v1/outfit/" + endpoint;
            assertFalse(patterns.stream().anyMatch(pattern -> matcher.match(pattern, path)), path);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void sourceAuthorityGatewayRouteRewritesOnlyToTheInternalUserServiceHandler() throws IOException {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        ClassPathResource routes = new ClassPathResource("application.yml");
        yaml.setResources(routes.exists() ? routes : new ClassPathResource("application.yaml"));
        var properties = yaml.getObject();
        assertNotNull(properties);
        String routePrefix = properties.stringPropertyNames().stream()
                .filter(key -> key.matches("spring\\.cloud\\.gateway\\.routes\\[\\d+\\]\\.id"))
                .filter(key -> "connector-source-authority".equals(properties.getProperty(key)))
                .map(key -> key.substring(0, key.length() - ".id".length()))
                .findFirst().orElseThrow();
        assertEquals("lb://user-service", properties.getProperty(routePrefix + ".uri"));
        assertEquals("Path=/connector/v1/authorization/check", properties.getProperty(routePrefix + ".predicates[0]"));
        assertEquals("RewritePath=/connector/v1/authorization/check, /users/internal/source-authority/check",
                properties.getProperty(routePrefix + ".filters[0]"));
    }

    @Test
    void encodedInternalRouteAliasIsRejectedBeforeAuthentication() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        List<MockServerWebExchange> exchanges = List.of(
                MockServerWebExchange.from(MockServerHttpRequest.method(HttpMethod.PUT,
                        URI.create("/users/money/%72efund?userId=99&amount=10000"))),
                MockServerWebExchange.from(MockServerHttpRequest.method(HttpMethod.GET,
                        URI.create("/addresses/%69nternal/99"))));

        for (MockServerWebExchange exchange : exchanges) {
            filter.filter(exchange, ignored -> Mono.empty()).block();
            assertEquals(HttpStatus.NOT_FOUND, exchange.getResponse().getStatusCode(),
                    exchange.getRequest().getURI().toString());
        }

        verify(client, never()).check(any(), any(), any(), any());
        verify(jwt, never()).parseToken(any());
    }

    @Test
    void encodedPathSeparatorIsRejectedAsAmbiguous() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.method(HttpMethod.GET,
                URI.create("/addresses/internal%2F99")));

        filter.filter(exchange, ignored -> Mono.empty()).block();

        assertEquals(HttpStatus.BAD_REQUEST, exchange.getResponse().getStatusCode());
        verify(client, never()).check(any(), any(), any(), any());
        verify(jwt, never()).parseToken(any());
    }

    @Test
    void encodedPublicProductIdStillReachesThePublicCatalogRoute() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        List<ServerWebExchange> forwarded = new ArrayList<>();
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.method(HttpMethod.GET,
                URI.create("/items/%31%39")));

        filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();

        assertEquals(1, forwarded.size());
        verify(client, never()).check(any(), any(), any(), any());
        verify(jwt, never()).parseToken(any());
    }

    @Test
    void encodedAccountRouteStillChecksThePathUserAndDeniesAnotherUsersBalance() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        when(jwt.parseToken("token")).thenReturn(41L);
        when(client.check(eq(41L), any(), any(), any())).thenAnswer(call -> {
            CurrentSourceAuthorizationClient.DecisionResponse response = validDecision(call, null);
            response.setAllowed("41".equals(call.getArgument(2)));
            return Mono.just(response);
        });
        List<ServerWebExchange> forwarded = new ArrayList<>();
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.method(HttpMethod.GET,
                URI.create("/credits/%62alance/99")).header("Authorization", "Bearer token"));

        filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();

        assertEquals(HttpStatus.FORBIDDEN, exchange.getResponse().getStatusCode());
        assertEquals(0, forwarded.size());
        verify(client).check(eq(41L), any(), eq("99"), any());
    }

    @Test
    void encodedAccountRouteAllowsOnlyTheAuthenticatedUsersBalance() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        when(jwt.parseToken("token")).thenReturn(41L);
        when(client.check(eq(41L), any(), any(), any())).thenAnswer(call -> Mono.just(validDecision(call, null)));
        List<ServerWebExchange> forwarded = new ArrayList<>();
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.method(HttpMethod.GET,
                URI.create("/credits/%62alance/41")).header("Authorization", "Bearer token"));

        filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();

        assertEquals(1, forwarded.size());
        verify(client).check(eq(41L), any(), eq("41"), any());
    }

    @Test
    void incompleteAllowDecisionIsRejectedInsteadOfForwarded() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        when(jwt.parseToken("token")).thenReturn(41L);
        when(client.check(eq(41L), any(), eq("41"), any())).thenReturn(Mono.just(decision(true, "41")));
        List<ServerWebExchange> forwarded = new ArrayList<>();
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/addresses")
                .header("Authorization", "Bearer token"));

        filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, exchange.getResponse().getStatusCode());
        assertEquals(0, forwarded.size());
    }

    @Test
    void allowDecisionForDifferentExplicitStoreIsRejected() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        when(jwt.parseToken("token")).thenReturn(41L);
        when(client.check(eq(41L), any(), eq("2001"), any()))
                .thenAnswer(call -> Mono.just(validDecision(call, "2002")));
        List<ServerWebExchange> forwarded = new ArrayList<>();
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/merchant/dashboard")
                .header("Authorization", "Bearer token")
                .header("X-Source-Store-Id", "2001"));

        filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, exchange.getResponse().getStatusCode());
        assertEquals(0, forwarded.size());
    }

    @Test
    void staleAllowDecisionIsRejected() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        when(jwt.parseToken("token")).thenReturn(41L);
        when(client.check(eq(41L), any(), eq("41"), any())).thenAnswer(call -> {
            CurrentSourceAuthorizationClient.DecisionResponse stale = validDecision(call, null);
            stale.setCheckedAt(Instant.now().minusSeconds(10).toString());
            return Mono.just(stale);
        });
        List<ServerWebExchange> forwarded = new ArrayList<>();
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/addresses")
                .header("Authorization", "Bearer token"));

        filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, exchange.getResponse().getStatusCode());
        assertEquals(0, forwarded.size());
    }

    @Test
    void futureAllowDecisionIsRejectedWithoutClockSkewGrace() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        when(jwt.parseToken("token")).thenReturn(41L);
        when(client.check(eq(41L), any(), eq("41"), any())).thenAnswer(call -> {
            CurrentSourceAuthorizationClient.DecisionResponse future = validDecision(call, null);
            future.setCheckedAt(Instant.now().plusSeconds(1).toString());
            return Mono.just(future);
        });
        List<ServerWebExchange> forwarded = new ArrayList<>();
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/addresses")
                .header("Authorization", "Bearer token"));

        filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, exchange.getResponse().getStatusCode());
        assertEquals(0, forwarded.size());
    }

    @Test
    void allowDecisionForDifferentCorrelationCannotAuthorizeCurrentRequest() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        when(jwt.parseToken("token")).thenReturn(41L);
        when(client.check(eq(41L), any(), eq("41"), any())).thenAnswer(call -> {
            CurrentSourceAuthorizationClient.DecisionResponse mismatched = validDecision(call, null);
            mismatched.setCorrelationId("another-request");
            return Mono.just(mismatched);
        });
        List<ServerWebExchange> forwarded = new ArrayList<>();
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/addresses")
                .header("Authorization", "Bearer token")
                .header("X-Request-Id", "caller-controlled-id"));

        filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, exchange.getResponse().getStatusCode());
        assertEquals(0, forwarded.size());
    }

    @Test
    void internalPaymentStatusLookupIsNotExposedThroughGateway() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/pay-orders/internal/biz/900").header("Authorization", "Bearer token"));

        filter.filter(exchange, ignored -> Mono.empty()).block();

        assertEquals(HttpStatus.NOT_FOUND, exchange.getResponse().getStatusCode());
        verify(client, never()).check(any(), any(), any(), any());
        verify(jwt, never()).parseToken(any());
    }

    @Test
    void internalPurchaseHistoryLookupIsNotExposedThroughGateway() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/orders/internal/user/item-ids?userId=99"));

        filter.filter(exchange, ignored -> Mono.empty()).block();

        assertEquals(HttpStatus.NOT_FOUND, exchange.getResponse().getStatusCode());
        verify(client, never()).check(any(), any(), any(), any());
        verify(jwt, never()).parseToken(any());
    }

    @Test
    void internalCartLookupIsNotExposedThroughGateway() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/carts/internal/user/99/item-ids")
                        .header("Authorization", "Bearer token"));

        filter.filter(exchange, ignored -> Mono.empty()).block();

        assertEquals(HttpStatus.NOT_FOUND, exchange.getResponse().getStatusCode());
        verify(client, never()).check(any(), any(), any(), any());
        verify(jwt, never()).parseToken(any());
    }

    @Test
    void internalShopNameLookupIsNotExposedThroughGateway() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/merchant/profile/shop-name?userId=2001")
                        .header("Authorization", "Bearer token"));

        filter.filter(exchange, ignored -> Mono.empty()).block();

        assertEquals(HttpStatus.NOT_FOUND, exchange.getResponse().getStatusCode());
        verify(client, never()).check(any(), any(), any(), any());
        verify(jwt, never()).parseToken(any());
    }

    @Test
    void unknownSearchPathDoesNotInheritPublicAccessFromItsPrefix() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/search/admin"));
        List<ServerWebExchange> forwarded = new ArrayList<>();

        filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();

        assertEquals(HttpStatus.NOT_FOUND, exchange.getResponse().getStatusCode());
        assertEquals(0, forwarded.size());
    }

    @Test
    void unknownSkuPathDoesNotInheritPublicAccessFromItsPrefix() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/skus/admin"));
        List<ServerWebExchange> forwarded = new ArrayList<>();

        filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();

        assertEquals(HttpStatus.NOT_FOUND, exchange.getResponse().getStatusCode());
        assertEquals(0, forwarded.size());
    }

    @Test
    void reviewedPublicSearchAndSkuReadsRemainAvailableWithoutManagerAuthority() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        List<String> paths = List.of("/search/list", "/skus", "/skus/7", "/skus/by-spu/9",
                "/skus/default-by-spu/9");

        for (String path : paths) {
            List<ServerWebExchange> forwarded = new ArrayList<>();
            MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get(path));
            filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();
            assertEquals(1, forwarded.size(), path);
        }

        verify(client, never()).check(any(), any(), any(), any());
        verify(jwt, never()).parseToken(any());
    }

    @Test
    void publicProductReadDoesNotTrustCallerSuppliedIdentityHeaders() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        List<ServerWebExchange> forwarded = new ArrayList<>();
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/items/19")
                .header("user-info", "999")
                .header("user-role", "2")
                .header("source-actor-id", "999")
                .header("source-store-id", "2001")
                .header("source-decision-id", "forged")
                .header("X-Source-Store-Id", "2001"));

        filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();

        assertEquals(1, forwarded.size());
        assertNull(forwarded.get(0).getRequest().getHeaders().getFirst("user-info"));
        assertNull(forwarded.get(0).getRequest().getHeaders().getFirst("user-role"));
        assertNull(forwarded.get(0).getRequest().getHeaders().getFirst("source-actor-id"));
        assertNull(forwarded.get(0).getRequest().getHeaders().getFirst("source-store-id"));
        assertNull(forwarded.get(0).getRequest().getHeaders().getFirst("source-decision-id"));
        assertNull(forwarded.get(0).getRequest().getHeaders().getFirst("X-Source-Store-Id"));
        verify(client, never()).check(any(), any(), any(), any());
        verify(jwt, never()).parseToken(any());
    }

    @Test
    void publicProductReadMayAttributeBehaviorOnlyToASignedJwtSubject() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, enabledProperties(), new AuthProperties());
        when(jwt.parseToken("token")).thenReturn(41L);
        List<ServerWebExchange> forwarded = new ArrayList<>();
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/items/19")
                .header("Authorization", "Bearer token")
                .header("user-info", "999")
                .header("user-role", "2")
                .header("source-actor-id", "999")
                .header("source-store-id", "2001")
                .header("source-decision-id", "forged")
                .header("X-Source-Store-Id", "2001"));

        filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();

        assertEquals(1, forwarded.size());
        assertEquals("41", forwarded.get(0).getRequest().getHeaders().getFirst("user-info"));
        assertNull(forwarded.get(0).getRequest().getHeaders().getFirst("user-role"));
        assertNull(forwarded.get(0).getRequest().getHeaders().getFirst("source-actor-id"));
        assertNull(forwarded.get(0).getRequest().getHeaders().getFirst("source-store-id"));
        assertNull(forwarded.get(0).getRequest().getHeaders().getFirst("source-decision-id"));
        assertNull(forwarded.get(0).getRequest().getHeaders().getFirst("X-Source-Store-Id"));
        verify(client, never()).check(any(), any(), any(), any());
    }

    @Test
    void legacyExcludedProductReadAlsoRebuildsIdentityOnlyFromSignedJwt() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthProperties auth = new AuthProperties();
        auth.setExcludePaths(java.util.Collections.singletonList("/items/{id}"));
        AuthGlobalFilter filter = filter(jwt, client, new SourceAuthorizationProperties(), auth);
        when(jwt.parseToken("token")).thenReturn(41L);
        List<ServerWebExchange> forwarded = new ArrayList<>();
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/items/19")
                .header("Authorization", "Bearer token")
                .header("user-info", "999")
                .header("user-role", "2")
                .header("source-actor-id", "999"));

        filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();

        assertEquals(1, forwarded.size());
        assertEquals("41", forwarded.get(0).getRequest().getHeaders().getFirst("user-info"));
        assertNull(forwarded.get(0).getRequest().getHeaders().getFirst("user-role"));
        assertNull(forwarded.get(0).getRequest().getHeaders().getFirst("source-actor-id"));
        verify(client, never()).check(any(), any(), any(), any());
    }

    @Test
    void platformUserAdministrationRequiresSignedRoleThreeAndReplacesCallerHeaders() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, new SourceAuthorizationProperties(), new AuthProperties());
        when(jwt.parseToken("platform-token")).thenReturn(700L);
        when(jwt.parseRole("platform-token")).thenReturn(3);
        List<ServerWebExchange> forwarded = new ArrayList<>();
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/users/admin/page")
                .header("Authorization", "Bearer platform-token")
                .header("user-info", "999")
                .header("user-role", "2"));

        filter.filter(exchange, request -> { forwarded.add(request); return Mono.empty(); }).block();

        assertEquals(1, forwarded.size());
        assertEquals("700", forwarded.get(0).getRequest().getHeaders().getFirst("user-info"));
        assertEquals("3", forwarded.get(0).getRequest().getHeaders().getFirst("user-role"));
        verify(client, never()).check(any(), any(), any(), any());
    }

    @Test
    void merchantRoleCannotAccessPlatformUserAdministration() {
        JwtTool jwt = mock(JwtTool.class);
        CurrentSourceAuthorizationClient client = mock(CurrentSourceAuthorizationClient.class);
        AuthGlobalFilter filter = filter(jwt, client, new SourceAuthorizationProperties(), new AuthProperties());
        when(jwt.parseToken("merchant-token")).thenReturn(22L);
        when(jwt.parseRole("merchant-token")).thenReturn(2);
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/users/admin/page")
                .header("Authorization", "Bearer merchant-token"));

        filter.filter(exchange, request -> Mono.empty()).block();

        assertEquals(HttpStatus.FORBIDDEN, exchange.getResponse().getStatusCode());
    }

    @Test
    void legacyCategoryWritesRequirePlatformRoleEvenWhenCategoryReadsArePublic() {
        JwtTool jwt = mock(JwtTool.class);
        AuthProperties auth = new AuthProperties();
        auth.setExcludePaths(java.util.Collections.singletonList("/categories"));
        AuthGlobalFilter filter = filter(jwt, mock(CurrentSourceAuthorizationClient.class), new SourceAuthorizationProperties(), auth);
        when(jwt.parseToken("merchant-token")).thenReturn(22L);
        when(jwt.parseRole("merchant-token")).thenReturn(2);
        when(jwt.parseToken("platform-token")).thenReturn(700L);
        when(jwt.parseRole("platform-token")).thenReturn(3);
        for (var request : List.of(MockServerHttpRequest.post("/categories"),
                MockServerHttpRequest.put("/categories/1"), MockServerHttpRequest.delete("/categories/1"))) {
            var merchant = MockServerWebExchange.from(request.header("Authorization", "Bearer merchant-token"));
            filter.filter(merchant, ignored -> { throw new AssertionError("Merchant category write reached downstream"); }).block();
            assertEquals(HttpStatus.FORBIDDEN, merchant.getResponse().getStatusCode());
        }
        var platform = MockServerWebExchange.from(MockServerHttpRequest.post("/categories")
                .header("Authorization", "Bearer platform-token"));
        var read = MockServerWebExchange.from(MockServerHttpRequest.get("/categories"));
        List<ServerWebExchange> forwarded = new ArrayList<>();
        GatewayFilterChain chain = request -> { forwarded.add(request); return Mono.empty(); };
        filter.filter(platform, chain).block();
        filter.filter(read, chain).block();
        assertEquals(2, forwarded.size());
        assertEquals("3", forwarded.get(0).getRequest().getHeaders().getFirst("user-role"));
        assertNull(forwarded.get(1).getRequest().getHeaders().getFirst("user-role"));
    }

    @Test
    void revokedTokenOverridesTheServersDefaultOkStatus() {
        JwtTool jwt = mock(JwtTool.class);
        when(jwt.parseToken("token")).thenReturn(41L);
        UserTokenRevocationStore store = mock(UserTokenRevocationStore.class);
        when(store.isRevoked(41L)).thenReturn(Mono.just(true));
        AuthGlobalFilter filter = new AuthGlobalFilter(new AuthProperties(), jwt,
                new SourceAuthorizationProperties(), new SourceAuthorizationRoutePolicy(),
                mock(CurrentSourceAuthorizationClient.class), store, mock(CurrentAccountRoleClient.class));
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/addresses")
                .header("Authorization", "Bearer token"));
        exchange.getResponse().setStatusCode(HttpStatus.OK);

        filter.filter(exchange, ignored -> { throw new AssertionError("Revoked JWT reached downstream"); }).block();

        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
    }

    private AuthGlobalFilter filter(JwtTool jwt, CurrentSourceAuthorizationClient client,
                                    SourceAuthorizationProperties properties, AuthProperties auth) {
        UserTokenRevocationStore revocationStore = mock(UserTokenRevocationStore.class);
        when(revocationStore.isRevoked(any())).thenReturn(Mono.just(false));
        CurrentAccountRoleClient roles = mock(CurrentAccountRoleClient.class);
        when(roles.matches(any(), any())).thenReturn(Mono.just(true));
        return new AuthGlobalFilter(auth, jwt, properties, new SourceAuthorizationRoutePolicy(), client, revocationStore, roles);
    }

    @Test
    void databaseRoleChangeRejectsAnOtherwiseValidOldPlatformToken() {
        JwtTool jwt = mock(JwtTool.class);
        when(jwt.parseToken("token")).thenReturn(700L);
        when(jwt.parseRole("token")).thenReturn(3);
        CurrentAccountRoleClient roles = mock(CurrentAccountRoleClient.class);
        when(roles.matches(700L, 3)).thenReturn(Mono.just(false));
        UserTokenRevocationStore revoked = mock(UserTokenRevocationStore.class);
        when(revoked.isRevoked(700L)).thenReturn(Mono.just(false));
        AuthGlobalFilter filter = new AuthGlobalFilter(new AuthProperties(), jwt,
                new SourceAuthorizationProperties(), new SourceAuthorizationRoutePolicy(),
                mock(CurrentSourceAuthorizationClient.class), revoked, roles);
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/shop/admin/shops")
                .header("Authorization", "Bearer token"));
        filter.filter(exchange, ignored -> { throw new AssertionError("Stale platform role reached downstream"); }).block();
        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
    }

    private SourceAuthorizationProperties enabledProperties() {
        SourceAuthorizationProperties properties = new SourceAuthorizationProperties();
        properties.setEnabled(true);
        return properties;
    }

    private CurrentSourceAuthorizationClient.DecisionResponse decision(boolean allowed, String resourceId) {
        CurrentSourceAuthorizationClient.DecisionResponse response = new CurrentSourceAuthorizationClient.DecisionResponse();
        response.setAllowed(allowed);
        response.setDecisionId("decision-1");
        response.setSourceInstanceId("zmall-primary");
        response.setResolvedResourceId(resourceId);
        return response;
    }

    private CurrentSourceAuthorizationClient.DecisionResponse validDecision(
            org.mockito.invocation.InvocationOnMock call, String resolvedOverride) {
        Long subjectId = call.getArgument(0);
        SourceAuthorizationRoutePolicy.Requirement requirement = call.getArgument(1);
        String requestedResourceId = call.getArgument(2);
        String correlationId = call.getArgument(3);
        CurrentSourceAuthorizationClient.DecisionResponse response = new CurrentSourceAuthorizationClient.DecisionResponse();
        response.setAllowed(true);
        response.setDecisionId("decision-1");
        response.setCorrelationId(correlationId);
        response.setCheckedAt(Instant.now().toString());
        response.setSourceInstanceId("zmall-primary");
        response.setResourceType(requirement.getResourceType());
        response.setSubjectUserId(subjectId);
        response.setRequestedResourceId(requestedResourceId);
        response.setCapability(requirement.getCapability());
        response.setPurpose(requirement.getPurpose());
        response.setAuthorizedFields(new HashSet<>(requirement.getFields()));
        response.setResolvedResourceId(resolvedOverride == null
                ? (requestedResourceId == null ? "2001" : requestedResourceId) : resolvedOverride);
        response.setAccountVersion(1L);
        response.setAssignmentVersion("STORE".equals(requirement.getResourceType()) ? 2L : 0L);
        response.setPolicyVersion("STORE".equals(requirement.getResourceType()) ? 3L
                : ("PLATFORM".equals(requirement.getResourceType()) ? 3L : 0L));
        return response;
    }
}
