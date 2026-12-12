package com.hmall.gateway.filters;

import com.hmall.gateway.config.AuthProperties;
import com.hmall.gateway.authorization.CurrentSourceAuthorizationClient;
import com.hmall.gateway.authorization.SourceAuthorizationProperties;
import com.hmall.gateway.authorization.SourceAuthorizationRoutePolicy;
import com.hmall.gateway.authorization.UserTokenRevocationStore;
import com.hmall.gateway.authorization.CurrentAccountRoleClient;
import com.hmall.common.config.JwtTool;
import com.hmall.common.enums.UserRole;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.UUID;

@Slf4j
@Component
@RequiredArgsConstructor
public class AuthGlobalFilter implements GlobalFilter, Ordered {

    private final AuthProperties authProperties;
    private final JwtTool jwtTool;
    private final SourceAuthorizationProperties sourceAuthorizationProperties;
    private final SourceAuthorizationRoutePolicy sourceAuthorizationRoutePolicy;
    private final CurrentSourceAuthorizationClient currentSourceAuthorizationClient;
    private final UserTokenRevocationStore userTokenRevocationStore;
    private final CurrentAccountRoleClient currentAccountRoleClient;
    private final AntPathMatcher antPathMatcher = new AntPathMatcher();

    /** 需要商家角色的路径模式
     * <p>注意：/shop/feed/{shopId} 是前台公开接口（用户查看商家推送），不能限制为商家。
     * 商家后台路径用精确匹配：/shop/fans/page, /shop/fans/stats, /shop/feed/page, /shop/feed/upload。
     * POST /shop/feed 和 DELETE /shop/feed/{feedId} 在 Service 层做角色与所有权校验。 */
    private static final List<String> MERCHANT_PATH_PATTERNS = List.of(
            "/merchant/**",
            "/orders/merchant/**",
            "/items/admin/**",
            "/coupons/admin/**",
            "/seckill/admin/**",
            "/shop/fans/page",
            "/shop/fans/stats",
            "/shop/feed/page",
            "/shop/feed/upload",
            "/users/verify"
    );
    /** 前台公开访问路径（硬编码，防止Nacos配置覆盖导致鉴权失败） */
    private static final List<String> PUBLIC_PATH_PATTERNS = List.of(
            "/seckill/items",
            "/seckill/items/**",
            "/seckill/coupons",
            "/seckill/coupons/**",
            "/coupons/available",
            "/coupons/item/**"
    );
    /** 服务间内部接口路径（禁止外部访问，仅允许来自微服务的调用） */
    private static final List<String> INTERNAL_PATH_PATTERNS = List.of(
            "/shop/internal/**",
            "/merchant/profile/shop-name",
            "/addresses/internal/**",
            "/comments/internal/**",
            "/carts/internal/**",
            "/users/internal/**",
            "/users/money/deduct",
            "/pay-orders/internal/**",
            "/users/money/refund",
            "/users/*/gender",
            "/items/internal/**",
            "/items/stock/deduct",
            "/items/stock/restore",
            "/orders/internal/**",
            "/coupons/internal/**",
            "/quota/**",
            "/credits/deduct",
            "/credits/confirm",
            "/credits/rollback",
            "/credits/recharge",
            "/credits/award",
            "/body-profile/internal/**",
            "/wardrobe/internal/**"
    );
    /** Source connector paths use their own short-lived HMAC credentials at the service boundary. */
    private static final List<String> CONNECTOR_PATH_PATTERNS = List.of(
            "/connector/v1/catalog",
            "/connector/v1/inventory",
            "/connector/v1/inventory/**",
            "/connector/v1/receipts",
            "/connector/v1/sales",
            "/connector/v1/authorization/check"
    );
    /** 商家管理员角色值 */
    private static final int ROLE_MERCHANT = 2;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {

        ServerHttpRequest request = exchange.getRequest();
        // Classify one decoded URI path; downstream route matching and controller path variables
        // interpret percent-encoded unreserved characters the same way.
        String path = request.getURI().getPath();
        log.info("【网关鉴权】请求路径: {}", path);

        if (hasNonCanonicalPath(request)) {
            exchange.getResponse().setStatusCode(HttpStatus.BAD_REQUEST);
            return exchange.getResponse().setComplete();
        }

        // 服务间内部接口：网关层直接拒绝，避免外部越权访问
        // 内部接口仅供微服务间通过 FeignClient 调用（不经网关）
        boolean isInternalPath = INTERNAL_PATH_PATTERNS.stream()
                .anyMatch(pattern -> antPathMatcher.match(pattern, path));
        if (isInternalPath) {
            log.warn("【网关鉴权】拒绝外部访问内部接口: {}", path);
            ServerHttpResponse response = exchange.getResponse();
            response.setStatusCode(HttpStatus.NOT_FOUND);
            return response.setComplete();
        }

        // Platform-wide user administration is a separate signed role. It must not fall
        // through to merchant authorization or a source/store capability check.
        if ("/users/admin".equals(path) || path.startsWith("/users/admin/")
                || "/shop/admin".equals(path) || path.startsWith("/shop/admin/")
                || path.startsWith("/orders/admin/")
                || path.startsWith("/items/admin/legacy-returns/platform/")
                || "/api/v1/outfit/agent/platform-stats".equals(path)
                || path.startsWith("/api/v1/outfit/agent/platform-stats/")) {
            return filterPlatformAdmin(exchange, chain, request);
        }

        // Do not require a consumer JWT on source integrations; item/trade services still verify HMAC,
        // nonce, merchant/store binding and per-resource scope before returning any data.
        if (CONNECTOR_PATH_PATTERNS.stream().anyMatch(pattern -> antPathMatcher.match(pattern, path))) {
            return chain.filter(exchange);
        }

        if (sourceAuthorizationProperties.isEnabled()) {
            return filterWithCurrentSourceAuthorization(exchange, chain, request, path);
        }

        if (!HttpMethod.GET.equals(request.getMethod()) && !HttpMethod.HEAD.equals(request.getMethod())
                && ("/categories".equals(path) || path.startsWith("/categories/"))) {
            return filterPlatformAdmin(exchange, chain, request);
        }

        // 后台管理路径即使匹配了excludePaths也需要鉴权
        boolean isAdminPath = MERCHANT_PATH_PATTERNS.stream()
                .anyMatch(pattern -> antPathMatcher.match(pattern, path));

        boolean excluded = isPublicSearchRead(request.getMethod(), path) || isExclude(path) || isPublicSkuReadPath(request.getMethod(), path);
        if (!isAdminPath && excluded) {
            log.info("【网关鉴权】路径已放行(公开路径): {}", path);
            return forwardPublicRequest(exchange, chain, request);
        }

        String token = null;
        List<String> authorizationHeaders = request.getHeaders().get("authorization");

        if (authorizationHeaders != null && !authorizationHeaders.isEmpty()) {
            token = authorizationHeaders.get(0);
        }

        // WebSocket 升级请求：浏览器原生 WS API 无法设置自定义 header，
        // 前端通过 ?token=xxx 传递，此处从 query param 提取并校验
        if (token == null) {
            String upgrade = request.getHeaders().getFirst("upgrade");
            if ("websocket".equalsIgnoreCase(upgrade)) {
                token = request.getQueryParams().getFirst("token");
                if (token != null && token.startsWith("Bearer ")) {
                    token = token.substring(7);
                }
            }
        }

        // 去掉"Bearer "前缀（兼容有/无前缀的token格式）
        if (token != null && token.startsWith("Bearer ")) {
            token = token.substring(7);
        }

        Long userId;
        Integer role;
        try {
            userId = jwtTool.parseToken(token);
            role = jwtTool.parseRole(token);
        } catch (Exception e) {
            log.warn("【网关鉴权】token验证失败, path={}", path);
            ServerHttpResponse response = exchange.getResponse();
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return response.setComplete();
        }

        return rejectStaleToken(exchange, userId, role).flatMap(revoked -> {
            if (revoked) {
                return exchange.getResponse().setComplete();
            }
            // 商家后台路径校验角色
            if (isAdminPath && (role == null || role != ROLE_MERCHANT)) {
                ServerHttpResponse response = exchange.getResponse();
                response.setStatusCode(HttpStatus.FORBIDDEN);
                return response.setComplete();
            }

            String userInfo = userId.toString();
            Integer finalRole = role;
            ServerWebExchange swe = exchange.mutate()
                    .request(builder -> builder.headers(headers -> {
                        headers.remove("user-info");
                        headers.remove("user-role");
                        headers.remove("source-actor-id");
                        headers.remove("source-store-id");
                        headers.remove("source-decision-id");
                        headers.set("user-info", userInfo);
                        if (finalRole != null) {
                            headers.set("user-role", finalRole.toString());
                        }
                    }))
                    .build();

            return chain.filter(swe);
        });
    }

    private Mono<Void> filterWithCurrentSourceAuthorization(ServerWebExchange exchange, GatewayFilterChain chain,
                                                              ServerHttpRequest request, String path) {
        HttpMethod method = request.getMethod();
        if (isCurrentAuthorizationPublicPath(method, path)) {
            return forwardPublicRequest(exchange, chain, request);
        }

        SourceAuthorizationRoutePolicy.Requirement requirement = sourceAuthorizationRoutePolicy.classify(method, path);
        if (requirement == null) {
            log.warn("Current source-authorization route is unmapped; denying request: method={}, path={}", method, path);
            exchange.getResponse().setStatusCode(HttpStatus.NOT_FOUND);
            return exchange.getResponse().setComplete();
        }

        String token = getToken(request);
        final Long subjectId;
        try {
            subjectId = jwtTool.parseToken(token);
        } catch (Exception e) {
            exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
            return exchange.getResponse().setComplete();
        }
        if (subjectId == null || subjectId <= 0) {
            exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
            return exchange.getResponse().setComplete();
        }

        return rejectRevokedToken(exchange, subjectId).flatMap(revoked -> {
            if (revoked) {
                return exchange.getResponse().setComplete();
            }

        String requestedResourceId = resolveRequestedResourceId(path, request, requirement, subjectId);
        // The decision correlation is generated by the trusted gateway, never copied from a caller.
        String correlationId = UUID.randomUUID().toString();
        return currentSourceAuthorizationClient.check(subjectId, requirement, requestedResourceId, correlationId)
                .flatMap(decision -> {
                    if (decision == null) {
                        exchange.getResponse().setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
                        return exchange.getResponse().setComplete();
                    }
                    if (!decision.isAllowed()) {
                        exchange.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
                        return exchange.getResponse().setComplete();
                    }
                    if (!isValidAllowDecision(decision, correlationId, subjectId, requirement, requestedResourceId)) {
                        log.warn("Malformed or stale current source authorization decision; denying request: method={}, path={}",
                                method, path);
                        exchange.getResponse().setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
                        return exchange.getResponse().setComplete();
                    }
                    String effectiveResource = decision.getResolvedResourceId();
                    if ("ACCOUNT".equals(requirement.getResourceType())
                            && !String.valueOf(subjectId).equals(effectiveResource)) {
                        exchange.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
                        return exchange.getResponse().setComplete();
                    }
                    // Existing ZMall merchant services scope their data through UserContext=user-info.
                    // Pass the source-authorized stable store ID there, while preserving the manager
                    // account separately for audit. Never let the caller choose this context directly.
                    if ("STORE".equals(requirement.getResourceType()) && !isNumeric(effectiveResource)) {
                        exchange.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
                        return exchange.getResponse().setComplete();
                    }
                    ServerWebExchange authorized = exchange.mutate().request(builder -> builder.headers(headers -> {
                        headers.remove("user-info");
                        headers.remove("user-role");
                        headers.remove("source-store-id");
                        headers.remove("source-actor-id");
                        headers.remove("source-decision-id");
                        headers.set("user-info", "STORE".equals(requirement.getResourceType())
                                ? effectiveResource : String.valueOf(subjectId));
                        headers.set("source-actor-id", String.valueOf(subjectId));
                        headers.set("source-decision-id", decision.getDecisionId());
                        if ("STORE".equals(requirement.getResourceType())) {
                            headers.set("source-store-id", effectiveResource);
                        }
                    })).build();
                    return chain.filter(authorized);
                })
                .onErrorResume(error -> {
                    log.warn("Current source authorization unavailable; denying request: method={}, path={}, cause={}",
                            method, path, error.getClass().getSimpleName());
                    exchange.getResponse().setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
                    return exchange.getResponse().setComplete();
                });
        });
    }

    private Mono<Void> filterPlatformAdmin(ServerWebExchange exchange, GatewayFilterChain chain,
                                            ServerHttpRequest request) {
        final Long userId;
        try {
            userId = jwtTool.parseToken(getToken(request));
        } catch (Exception invalidToken) {
            exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
            return exchange.getResponse().setComplete();
        }
        if (userId == null || userId <= 0) {
            exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
            return exchange.getResponse().setComplete();
        }
        Integer role = jwtTool.parseRole(getToken(request));
        if (role == null || role != UserRole.PLATFORM_ADMIN) {
            exchange.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
            return exchange.getResponse().setComplete();
        }
        return rejectStaleToken(exchange, userId, role).flatMap(revoked -> {
            if (revoked) {
                return exchange.getResponse().setComplete();
            }
        ServerWebExchange trustedAdmin = exchange.mutate().request(builder -> builder.headers(headers -> {
            headers.remove("user-info");
            headers.remove("user-role");
            headers.remove("source-actor-id");
            headers.remove("source-store-id");
            headers.remove("source-decision-id");
            headers.set("user-info", String.valueOf(userId));
            headers.set("user-role", String.valueOf(UserRole.PLATFORM_ADMIN));
        })).build();
        return chain.filter(trustedAdmin);
        });
    }

    private Mono<Boolean> rejectRevokedToken(ServerWebExchange exchange, Long userId) {
        return userTokenRevocationStore.isRevoked(userId)
                .doOnNext(revoked -> {
                    if (revoked) {
                        exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
                    }
                })
                .onErrorResume(error -> {
                    log.warn("Token revocation state unavailable; denying request for userId={}", userId);
                    exchange.getResponse().setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
                    return Mono.just(true);
                });
    }

    private Mono<Boolean> rejectStaleToken(ServerWebExchange exchange, Long userId, Integer signedRole) {
        return rejectRevokedToken(exchange, userId).flatMap(revoked -> {
            if (revoked) return Mono.just(true);
            return currentAccountRoleClient.matches(userId, signedRole).map(matches -> {
                if (!matches) exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
                return !matches;
            }).onErrorResume(unavailable -> {
                exchange.getResponse().setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
                return Mono.just(true);
            });
        });
    }

    private boolean isValidAllowDecision(CurrentSourceAuthorizationClient.DecisionResponse decision,
                                         String correlationId, Long subjectId,
                                         SourceAuthorizationRoutePolicy.Requirement requirement,
                                         String requestedResourceId) {
        if (isBlank(decision.getDecisionId()) || !correlationId.equals(decision.getCorrelationId())
                || !sourceAuthorizationProperties.getInstanceId().equals(decision.getSourceInstanceId())
                || !requirement.getResourceType().equals(decision.getResourceType())
                || !subjectId.equals(decision.getSubjectUserId())
                || !sameNullable(requestedResourceId, decision.getRequestedResourceId())
                || !requirement.getCapability().equals(decision.getCapability())
                || !requirement.getPurpose().equals(decision.getPurpose())
                || !requirement.getFields().equals(decision.getAuthorizedFields())
                || isBlank(decision.getResolvedResourceId())) return false;
        if (requestedResourceId != null && !requestedResourceId.equals(decision.getResolvedResourceId())) return false;

        final java.time.Instant checkedAt;
        try {
            checkedAt = java.time.Instant.parse(decision.getCheckedAt());
        } catch (Exception malformedTimestamp) {
            return false;
        }
        java.time.Instant now = java.time.Instant.now();
        if (checkedAt.isAfter(now) || checkedAt.isBefore(now.minusSeconds(5))) return false;

        if (decision.getAccountVersion() <= 0) return false;
        if ("STORE".equals(requirement.getResourceType())) {
            return decision.getAssignmentVersion() > 0 && decision.getPolicyVersion() > 0;
        }
        if ("PLATFORM".equals(requirement.getResourceType())) {
            return decision.getAssignmentVersion() == 0 && decision.getPolicyVersion() > 0
                    && sourceAuthorizationProperties.getInstanceId().equals(decision.getResolvedResourceId());
        }
        return "ACCOUNT".equals(requirement.getResourceType())
                && String.valueOf(subjectId).equals(decision.getResolvedResourceId())
                && decision.getAssignmentVersion() == 0 && decision.getPolicyVersion() == 0;
    }

    private boolean sameNullable(String left, String right) {
        return left == null ? right == null : left.equals(right);
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private boolean hasNonCanonicalPath(ServerHttpRequest request) {
        String rawPath = request.getURI().getRawPath();
        if (rawPath == null || rawPath.isEmpty() || !rawPath.startsWith("/")) return true;
        if (rawPath.indexOf(';') >= 0 || rawPath.indexOf('\\') >= 0
                || rawPath.contains("//")) return true;
        if (rawPath.length() > 1 && rawPath.endsWith("/")) return true;
        if (hasAmbiguousPercentEncoding(rawPath)) return true;
        String decodedPath = request.getURI().getPath();
        if (decodedPath == null || !decodedPath.startsWith("/") || decodedPath.contains("//")
                || decodedPath.indexOf(';') >= 0 || decodedPath.indexOf('\\') >= 0
                || (decodedPath.length() > 1 && decodedPath.endsWith("/"))) return true;
        for (String segment : decodedPath.substring(1).split("/", -1)) {
            if (".".equals(segment) || "..".equals(segment)) return true;
        }
        return false;
    }

    private boolean hasAmbiguousPercentEncoding(String rawPath) {
        for (int i = 0; i < rawPath.length(); i++) {
            if (rawPath.charAt(i) != '%') continue;
            if (i + 2 >= rawPath.length()) return true;
            int high = Character.digit(rawPath.charAt(i + 1), 16);
            int low = Character.digit(rawPath.charAt(i + 2), 16);
            if (high < 0 || low < 0) return true;
            int decoded = (high << 4) | low;
            if (decoded < 0x80 && !isUnreservedAscii((char) decoded)) return true;
            i += 2;
        }
        return false;
    }

    private boolean isUnreservedAscii(char value) {
        return (value >= 'a' && value <= 'z') || (value >= 'A' && value <= 'Z')
                || (value >= '0' && value <= '9') || value == '-' || value == '.'
                || value == '_' || value == '~';
    }

    private Mono<Void> forwardPublicRequest(ServerWebExchange exchange, GatewayFilterChain chain,
                                            ServerHttpRequest request) {
        // Public/excluded access must not trust caller-supplied identity headers. A valid signed JWT
        // may still identify the viewer for behavior attribution, but it does not gate the request.
        Long authenticatedSubject = null;
        String token = getToken(request);
        if (token != null && !token.isEmpty()) {
            try {
                Long parsedSubject = jwtTool.parseToken(token);
                if (parsedSubject != null && parsedSubject > 0) authenticatedSubject = parsedSubject;
            } catch (Exception ignored) {
                // Invalid/expired tokens do not make a public read private; they simply carry no identity.
            }
        }
        final Long trustedSubject = authenticatedSubject;
        ServerWebExchange publicRead = exchange.mutate().request(builder -> builder.headers(headers -> {
            headers.remove("user-info");
            headers.remove("user-role");
            headers.remove("source-actor-id");
            headers.remove("source-store-id");
            headers.remove("source-decision-id");
            headers.remove("X-Source-Store-Id");
            if (trustedSubject != null) headers.set("user-info", trustedSubject.toString());
        })).build();
        return chain.filter(publicRead);
    }

    private String getToken(ServerHttpRequest request) {
        String token = request.getHeaders().getFirst("authorization");
        if (token == null && "websocket".equalsIgnoreCase(request.getHeaders().getFirst("upgrade"))) {
            token = request.getQueryParams().getFirst("token");
        }
        if (token != null && token.startsWith("Bearer ")) token = token.substring(7);
        return token;
    }

    private String resolveRequestedResourceId(String path, ServerHttpRequest request,
                                               SourceAuthorizationRoutePolicy.Requirement requirement,
                                               Long subjectId) {
        if ("ACCOUNT".equals(requirement.getResourceType())) {
            if (path.startsWith("/credits/balance/")) {
                return path.substring("/credits/balance/".length());
            }
            return String.valueOf(subjectId);
        }
        if ("PLATFORM".equals(requirement.getResourceType())) {
            return sourceAuthorizationProperties.getInstanceId();
        }
        String requested = request.getHeaders().getFirst("X-Source-Store-Id");
        if (requested == null) requested = request.getQueryParams().getFirst("storeId");
        if (requested == null) requested = request.getQueryParams().getFirst("shopId");
        return requested;
    }

    private boolean isPublicSearchRead(HttpMethod method, String path) {
        if (HttpMethod.POST.equals(method)) return "/search/filters".equals(path);
        return (HttpMethod.GET.equals(method) || HttpMethod.HEAD.equals(method))
                && ("/search/list".equals(path) || "/categories".equals(path));
    }

    private boolean isCurrentAuthorizationPublicPath(HttpMethod method, String path) {
        if (method == null) return false;
        boolean read = HttpMethod.GET.equals(method) || HttpMethod.HEAD.equals(method);
        if ((HttpMethod.POST.equals(method) && ("/users/login".equals(path) || "/users/register".equals(path)))) return true;
        if (isPublicSearchRead(method, path)) return true;
        if (!read) return false;
        if ("/hi".equals(path) || "/doc.html".equals(path) || path.startsWith("/webjars/")
                || path.startsWith("/swagger-resources/") || path.startsWith("/v2/api-docs/")
                || path.startsWith("/uploads/")) return true;
        if ("/items".equals(path) || "/items/".equals(path) || "/items/page".equals(path)
                || path.matches("/items/[0-9]+")) return true;
        if ("/skus".equals(path) || "/skus/".equals(path)
                || path.matches("/skus/[0-9]+")
                || path.matches("/skus/by-spu/[0-9]+")
                || path.matches("/skus/default-by-spu/[0-9]+")) return true;
        if ("/shop/list".equals(path) || path.matches("/shop/info/[0-9]+")
                || path.matches("/shop/feed/[0-9]+")) return true;
        if (path.matches("/comments/item/[0-9]+")) return true;
        if ("/coupons/available".equals(path) || path.matches("/coupons/item/[0-9]+")) return true;
        if ("/seckill/items".equals(path) || "/seckill/coupons".equals(path)) return true;
        return path.equals("/items/size-chart/reference") || path.equals("/items/size-chart/templates")
                || path.startsWith("/items/size-chart/item/");
    }

    private boolean isNumeric(String value) {
        if (value == null || value.isEmpty()) return false;
        try {
            return Long.parseLong(value) > 0;
        } catch (NumberFormatException invalidStoreId) {
            return false;
        }
    }

    private boolean isExclude(String path) {
        // 先检查硬编码的公开路径
        for (String pathPattern : PUBLIC_PATH_PATTERNS) {
            if (antPathMatcher.match(pathPattern, path)) {
                return true;
            }
        }
        // 再检查配置文件中的排除路径
        List<String> excludePaths = authProperties.getExcludePaths();
        if (excludePaths != null) {
            for (String pathPattern : excludePaths) {
                if (antPathMatcher.match(pathPattern, path)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isPublicSkuReadPath(HttpMethod method, String path) {
        if (method == null || !(HttpMethod.GET.equals(method) || HttpMethod.HEAD.equals(method))) {
            return false;
        }
        return "/skus".equals(path) || "/skus/".equals(path)
                || path.matches("/skus/[0-9]+")
                || path.matches("/skus/by-spu/[0-9]+")
                || path.matches("/skus/default-by-spu/[0-9]+");
    }

    @Override
    public int getOrder() {
        return 0;
    }
}
